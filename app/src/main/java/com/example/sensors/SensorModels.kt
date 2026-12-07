package com.example.sensors

import android.hardware.Sensor
import com.example.protocol.EarbudIdentitySource
import com.example.protocol.EarbudSide
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

enum class AcquisitionProfile(val displayName: String, val description: String) {
  SCIENTIFIC_FULL(
    "Full Scientific",
    "100 Hz Accel/Gyro/Uncal/GameRV, 50 Hz RV/Grav/LinAcc, 25 Hz Mag, 5 Hz Baro, 100ms FIFO batch"
  ),
  ENERGY_SAVING(
    "Energy Saving",
    "50 Hz Accel/Gyro/GameRV, 25 Hz RV/Grav/LinAcc, 10 Hz Mag, 2 Hz Baro, 500ms FIFO batch"
  ),
  CUSTOM("Custom", "User-configured per-sensor sampling rates & batch latency")
}

enum class OperatingMode(val label: String, val description: String) {
  DEEP_DIAGNOSTICS(
    "Deep Diagnostics",
    "Full packet monitor, hex logging, descriptor tracing & live waveform charts"
  ),
  SKI_ENDURANCE(
    "Ski Endurance",
    "Pacchetti e campioni nei binari, statistiche e anomalie nel log diagnostico"
  )
}

enum class SensorSourceType {
  ANDROID_TORSO_IMU,
  AIRPODS_REMOTE_HID,
  REPLAY_FIXTURE,
  EXTERNAL_LINUX_MOUSEPODS
}

enum class DualAcquisitionMode(val label: String) {
  PHONE_ONLY("Phone Torso IMU Only"),
  PHONE_PLUS_LEFT("Phone + Left Boot (AirPod)"),
  PHONE_PLUS_RIGHT("Phone + Right Boot (AirPod)"),
  PHONE_PLUS_UNKNOWN("Phone + Unassigned AirPod"),
  PHONE_PLUS_ALTERNATING("Phone + AirPods in succession"),
  PHONE_PLUS_DUAL_CANDIDATE("Phone + Dual Candidate (Unverified)"),
  PHONE_PLUS_DUAL("Phone + Dual Boot (Verified)")
}

enum class AirPodsStreamMode(val label: String) {
  SINGLE_FUSED("Single Fused"),
  SINGLE_RAW("Single Raw"),
  SINGLE_COMBINED("Single Combined"),
  DUAL_FUSED("Dual Fused (Experimental)"),
  DUAL_RAW("Dual Raw (Experimental)"),
  DUAL_COMBINED("Dual Combined (Experimental)")
}

/**
 * Independent per-source AirPods stream states per Acquisition Fix v2.3 Section 4.
 * Historical sample counts remain strictly separate from active status.
 */
enum class StreamSourceState(val label: String) {
  UNAVAILABLE("UNAVAILABLE"),
  DISCOVERED("DISCOVERED"),
  STREAM_REQUESTED("STREAM_REQUESTED"),
  STREAM_ACTIVE("STREAM_ACTIVE"),
  STREAM_STALE("STREAM_STALE"),
  DISCONNECTED("DISCONNECTED"),
  IDENTITY_UNKNOWN("IDENTITY_UNKNOWN"),
  DUAL_CANDIDATE("DUAL_CANDIDATE"),
  DUAL_VERIFIED("DUAL_VERIFIED")
}

data class SamplingConfig(
  val profile: AcquisitionProfile = AcquisitionProfile.SCIENTIFIC_FULL,
  val accelerometerHz: Int = 100,
  val gyroscopeHz: Int = 100,
  val accelerometerUncalibratedHz: Int = 100,
  val gyroscopeUncalibratedHz: Int = 100,
  val gameRotationVectorHz: Int = 100,
  val rotationVectorHz: Int = 50,
  val magneticFieldHz: Int = 25,
  val magneticFieldUncalibratedHz: Int = 25,
  val gravityHz: Int = 50,
  val linearAccelerationHz: Int = 50,
  val pressureHz: Int = 5,
  val maxBatchLatencyMs: Int = 100,
  val airPodsTargetHz: Int = 100,
  val includeUncalibratedMagnetometer: Boolean = true,
  val airPodsIncludeRaw: Boolean = false
) {
  companion object {
    fun forProfile(profile: AcquisitionProfile): SamplingConfig = when (profile) {
      AcquisitionProfile.SCIENTIFIC_FULL -> SamplingConfig(profile = AcquisitionProfile.SCIENTIFIC_FULL)
      AcquisitionProfile.ENERGY_SAVING -> SamplingConfig(
        profile = AcquisitionProfile.ENERGY_SAVING,
        accelerometerHz = 50,
        gyroscopeHz = 50,
        accelerometerUncalibratedHz = 50,
        gyroscopeUncalibratedHz = 50,
        gameRotationVectorHz = 50,
        rotationVectorHz = 25,
        magneticFieldHz = 10,
        magneticFieldUncalibratedHz = 0,
        gravityHz = 25,
        linearAccelerationHz = 25,
        pressureHz = 2,
        maxBatchLatencyMs = 500,
        airPodsTargetHz = 50,
        includeUncalibratedMagnetometer = false
      )
      AcquisitionProfile.CUSTOM -> SamplingConfig(profile = AcquisitionProfile.CUSTOM)
    }
  }
}

data class SensorInventoryEntry(
  val sensorType: Int,
  val stringType: String,
  val name: String,
  val vendor: String,
  val version: Int,
  val resolution: Float,
  val maximumRange: Float,
  val minDelayUs: Int,
  val maxDelayUs: Int,
  val fifoMaxEventCount: Int,
  val fifoReservedEventCount: Int,
  val powerMa: Float,
  val isWakeUpSensor: Boolean,
  val requestedHz: Int,
  val actualHz: Double,
  val lastAccuracyStatus: Int?,
  val units: String,
  val coordinateConvention: String,
  val available: Boolean
)

data class AndroidSensorSample(
  val sensorType: Int,
  val accuracy: Int,
  val eventTimestampNs: Long,
  val arrivalElapsedNs: Long,
  val values: FloatArray
) {
  override fun equals(other: Any?): Boolean {
    if (this === other) return true
    if (other !is AndroidSensorSample) return false
    return sensorType == other.sensorType &&
      eventTimestampNs == other.eventTimestampNs &&
      values.contentEquals(other.values)
  }

  override fun hashCode(): Int {
    var result = sensorType
    result = 31 * result + eventTimestampNs.hashCode()
    result = 31 * result + values.contentHashCode()
    return result
  }
}

data class AirPodsFusedSample(
  val sessionId: String,
  val sensorId: String,
  val earbudSide: EarbudSide,
  val identitySource: EarbudIdentitySource = EarbudIdentitySource.UNRESOLVED,
  val connectionSegmentId: Int = 1,
  val segmentId: Int, // sensorSegmentId
  val sampleIndex: Long,
  val sensorTimestampRaw: Long?,
  val sensorTimestampNs: Long?,
  val hostMonotonicNs: Long,
  val hostUtcMs: Long,
  val qw: Float,
  val qx: Float,
  val qy: Float,
  val qz: Float,
  val gyroXDps: Float,
  val gyroYDps: Float,
  val gyroZDps: Float,
  val userAccelXG: Float,
  val userAccelYG: Float,
  val userAccelZG: Float,
  val gravityXG: Float,
  val gravityYG: Float,
  val gravityZG: Float,
  val sampleCounter: Long?, // u16 LE at offset 54..55 (observed counter) or null
  val sampleCounterU32: Long? = null, // full u32 LE at offset 54..57 preserved
  val counterBytes54to57: ByteArray = ByteArray(0),
  val motionState: Int?,
  val experimentalMotionEnergy: Float?,
  val qualityFlags: Int,
  val rawPacketIndex: Long,
  val subPacketIndex: Int = 0,
  val generationCounter: Int = 0,
  val wireDeviceId: Int = 7,
  val rawSideBit: Int = 0,
  val headerSideFlag: Int = 0,
  val decoderVersion: String,
  val isValid: Boolean,
  val originalReport: ByteArray
) {
  val motionEnergy: Float? get() = experimentalMotionEnergy

  override fun equals(other: Any?): Boolean {
    if (this === other) return true
    if (other !is AirPodsFusedSample) return false
    return sampleIndex == other.sampleIndex &&
      sensorId == other.sensorId &&
      hostMonotonicNs == other.hostMonotonicNs &&
      rawPacketIndex == other.rawPacketIndex &&
      subPacketIndex == other.subPacketIndex
  }

  override fun hashCode(): Int =
    31 * (31 * sensorId.hashCode() + sampleIndex.hashCode()) + rawPacketIndex.hashCode()
}

data class AirPodsRawSample(
  val sessionId: String,
  val sensorId: String,
  val streamKind: String, // "accel" or "gyro"
  val earbudSide: EarbudSide,
  val identitySource: EarbudIdentitySource = EarbudIdentitySource.UNRESOLVED,
  val connectionSegmentId: Int = 1,
  val segmentId: Int, // sensorSegmentId
  val sampleIndex: Long,
  val sensorTimestampRaw: Long?,
  val hostMonotonicNs: Long,
  val hostUtcMs: Long,
  val rawX: Int,
  val rawY: Int,
  val rawZ: Int,
  val additionalRawInts: IntArray = IntArray(0),
  val physicalX: Float, // NaN when units are NOT verified from HID descriptor
  val physicalY: Float,
  val physicalZ: Float,
  val units: String,
  val unitsVerifiedFromDescriptor: Boolean = false,
  val layoutSource: String = "UNVERIFIED",
  val statusFlags: Int?,
  val rawPacketIndex: Long,
  val subPacketIndex: Int = 0,
  val generationCounter: Int = 0,
  val wireDeviceId: Int = 0,
  val originalReport: ByteArray
) {
  val sensorTimestampNs: Long?
    get() = sensorTimestampRaw?.takeIf {
      layoutSource == DescriptorDrivenRawDecoder.AIRPODS3_CLOCK_MICROS && it in 1..Long.MAX_VALUE / 1_000
    }?.times(1_000L)

  override fun equals(other: Any?): Boolean {
    if (this === other) return true
    if (other !is AirPodsRawSample) return false
    return sampleIndex == other.sampleIndex &&
      streamKind == other.streamKind &&
      sensorId == other.sensorId &&
      rawPacketIndex == other.rawPacketIndex &&
      subPacketIndex == other.subPacketIndex
  }

  override fun hashCode(): Int =
    31 * (31 * streamKind.hashCode() + sampleIndex.hashCode()) + rawPacketIndex.hashCode()
}

data class StreamHealthStats(
  val streamName: String,
  val isAvailable: Boolean = false,
  val isActive: Boolean = false,
  val requestedHz: Double = 0.0,
  val actualHz: Double = 0.0,
  val sampleCount: Long = 0L,
  val meanIntervalMs: Double = 0.0,
  val medianIntervalMs: Double = 0.0,
  val p95JitterMs: Double = 0.0,
  val p99JitterMs: Double = 0.0,
  val maxIntervalMs: Double = 0.0,
  val missingEstimate: Long = 0L,
  val duplicateCount: Long = 0L,
  val dataGapCount: Long = 0L,
  val longestGapMs: Double = 0.0,
  val packetErrors: Long = 0L,
  val uptimeMs: Long = 0L,
  val lastSampleArrivalNs: Long = 0L,
  val sensorId: String? = null,
  val connectionSegmentId: Int? = null,
  val segmentId: Int? = null,
  val timestampCount: Long? = null,
  val timestampBasis: String? = null,
  val deviceCounterConfirmedGapCount: Long? = null,
  val estimatedMissingSensorSlots: Long? = null
)

interface SensorSource {
  val sourceId: String
  val sourceType: SensorSourceType
  val isRunning: StateFlow<Boolean>
  suspend fun start(config: SamplingConfig)
  suspend fun stop()
}

object AndroidSensorDescriptor {
  fun csvFileNameForType(type: Int): String? = when (type) {
    Sensor.TYPE_ACCELEROMETER -> "phone_accelerometer.csv"
    Sensor.TYPE_GYROSCOPE -> "phone_gyroscope.csv"
    Sensor.TYPE_ACCELEROMETER_UNCALIBRATED -> "phone_accelerometer_uncalibrated.csv"
    Sensor.TYPE_GYROSCOPE_UNCALIBRATED -> "phone_gyroscope_uncalibrated.csv"
    Sensor.TYPE_ROTATION_VECTOR -> "phone_rotation_vector.csv"
    Sensor.TYPE_GAME_ROTATION_VECTOR -> "phone_game_rotation_vector.csv"
    Sensor.TYPE_MAGNETIC_FIELD -> "phone_magnetometer.csv"
    Sensor.TYPE_MAGNETIC_FIELD_UNCALIBRATED -> "phone_magnetometer_uncalibrated.csv"
    Sensor.TYPE_GRAVITY -> "phone_gravity.csv"
    Sensor.TYPE_LINEAR_ACCELERATION -> "phone_linear_acceleration.csv"
    Sensor.TYPE_PRESSURE -> "phone_barometer.csv"
    else -> null
  }

  fun unitsForType(type: Int): String = when (type) {
    Sensor.TYPE_ACCELEROMETER,
    Sensor.TYPE_ACCELEROMETER_UNCALIBRATED,
    Sensor.TYPE_GRAVITY,
    Sensor.TYPE_LINEAR_ACCELERATION -> "m/s^2"
    Sensor.TYPE_GYROSCOPE,
    Sensor.TYPE_GYROSCOPE_UNCALIBRATED -> "rad/s"
    Sensor.TYPE_MAGNETIC_FIELD,
    Sensor.TYPE_MAGNETIC_FIELD_UNCALIBRATED -> "uT"
    Sensor.TYPE_ROTATION_VECTOR,
    Sensor.TYPE_GAME_ROTATION_VECTOR -> "unitless_quaternion_components"
    Sensor.TYPE_PRESSURE -> "hPa"
    else -> "UNAVAILABLE"
  }

  fun requestedHzForType(type: Int, config: SamplingConfig): Int = when (type) {
    Sensor.TYPE_ACCELEROMETER -> config.accelerometerHz
    Sensor.TYPE_GYROSCOPE -> config.gyroscopeHz
    Sensor.TYPE_ACCELEROMETER_UNCALIBRATED -> config.accelerometerUncalibratedHz
    Sensor.TYPE_GYROSCOPE_UNCALIBRATED -> config.gyroscopeUncalibratedHz
    Sensor.TYPE_GAME_ROTATION_VECTOR -> config.gameRotationVectorHz
    Sensor.TYPE_ROTATION_VECTOR -> config.rotationVectorHz
    Sensor.TYPE_MAGNETIC_FIELD -> config.magneticFieldHz
    Sensor.TYPE_MAGNETIC_FIELD_UNCALIBRATED -> if (config.includeUncalibratedMagnetometer) config.magneticFieldUncalibratedHz else 0
    Sensor.TYPE_GRAVITY -> config.gravityHz
    Sensor.TYPE_LINEAR_ACCELERATION -> config.linearAccelerationHz
    Sensor.TYPE_PRESSURE -> config.pressureHz
    else -> 0
  }
}
