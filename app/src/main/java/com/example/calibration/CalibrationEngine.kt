package com.example.calibration

import com.example.protocol.EarbudSide
import com.example.sensors.AndroidSensorSample
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs
import kotlin.math.sqrt

enum class CalibrationQuality {
  GOOD,
  FAIR,
  POOR,
  NOT_CALIBRATED
}

enum class CalibrationTarget(val label: String) {
  TORSO("Pixel 8 Torso IMU"),
  LEFT_BOOT("Left Boot (AirPod)"),
  RIGHT_BOOT("Right Boot (AirPod)")
}

enum class CalibrationPhase(val title: String, val instruction: String) {
  IDLE("Ready", "Choose target mount and enter mounting notes before starting."),
  STATIONARY_UPRIGHT(
    "Step 1: Stationary Upright (10 s)",
    "Keep the ski boot / torso phone completely still in neutral upright stance for 10 seconds to measure gravity & gyroscope bias."
  ),
  GUIDED_PITCH_ROTATION(
    "Step 2: Guided Forward/Back Pitch",
    "Perform 3 slow, controlled forward-backward tilts (~30 deg) to identify the forward X-axis & lateral Y-axis."
  ),
  GUIDED_ROLL_ROTATION(
    "Step 3: Guided Left/Right Roll",
    "Perform 3 slow side-to-side edge tilts (~30 deg) to validate the right-handed orthogonal basis (X=forward, Y=left, Z=up)."
  ),
  COMPLETED("Calibration Complete", "Profile computed and ready to save without altering raw recorded data.")
}

data class CalibrationProfile(
  val target: CalibrationTarget,
  val coordinateConvention: String = "right_handed_X_forward_Y_left_Z_up",
  val mountingLocation: String,
  val phoneOrientation: String,
  val rotationMatrixRowMajor: List<Float>, // 3x3 sensor-to-body matrix
  val quaternionWxyz: List<Float>, // w, x, y, z
  val gyroBias: List<Float>, // rad/s (phone) or deg/s (AirPods)
  val gravityBaseline: List<Float>,
  val stationaryStdDev: Float,
  val calibrationQuality: CalibrationQuality,
  val calibrationTimestampUtcMs: Long,
  val calibrationMonotonicNs: Long,
  val mountingNotes: String
)

/**
 * Computes independent sensor-to-torso and sensor-to-boot 3D orientation transformations
 * using stationary gravity alignment + guided pitch/roll axis excitation.
 * Never mutates raw IMU samples; transforms are stored purely as metadata profiles.
 */
class CalibrationEngine {

  private val _phase = MutableStateFlow(CalibrationPhase.IDLE)
  val phase: StateFlow<CalibrationPhase> = _phase.asStateFlow()

  private val _progress = MutableStateFlow(0f)
  val progress: StateFlow<Float> = _progress.asStateFlow()

  private val _torsoProfile = MutableStateFlow<CalibrationProfile?>(null)
  val torsoProfile: StateFlow<CalibrationProfile?> = _torsoProfile.asStateFlow()

  private val _leftProfile = MutableStateFlow<CalibrationProfile?>(null)
  val leftProfile: StateFlow<CalibrationProfile?> = _leftProfile.asStateFlow()

  private val _rightProfile = MutableStateFlow<CalibrationProfile?>(null)
  val rightProfile: StateFlow<CalibrationProfile?> = _rightProfile.asStateFlow()

  private val stationaryAccel = mutableListOf<FloatArray>()
  private val stationaryGyro = mutableListOf<FloatArray>()
  private val pitchGyro = mutableListOf<FloatArray>()
  private val rollGyro = mutableListOf<FloatArray>()
  val rawCalibrationSamples = mutableListOf<AndroidSensorSample>()

  fun beginWizard() {
    stationaryAccel.clear()
    stationaryGyro.clear()
    pitchGyro.clear()
    rollGyro.clear()
    rawCalibrationSamples.clear()
    _progress.value = 0f
    _phase.value = CalibrationPhase.STATIONARY_UPRIGHT
  }

  fun advancePhase(
    target: CalibrationTarget,
    mountingLocation: String,
    phoneOrientation: String,
    mountingNotes: String,
    utcMs: Long,
    monotonicNs: Long
  ): CalibrationProfile? {
    return when (_phase.value) {
      CalibrationPhase.STATIONARY_UPRIGHT -> {
        _phase.value = CalibrationPhase.GUIDED_PITCH_ROTATION
        _progress.value = 0.35f
        null
      }
      CalibrationPhase.GUIDED_PITCH_ROTATION -> {
        _phase.value = CalibrationPhase.GUIDED_ROLL_ROTATION
        _progress.value = 0.7f
        null
      }
      CalibrationPhase.GUIDED_ROLL_ROTATION -> {
        val profile = computeProfile(
          target = target,
          mountingLocation = mountingLocation,
          phoneOrientation = phoneOrientation,
          mountingNotes = mountingNotes,
          utcMs = utcMs,
          monotonicNs = monotonicNs
        )
        when (target) {
          CalibrationTarget.TORSO -> _torsoProfile.value = profile
          CalibrationTarget.LEFT_BOOT -> _leftProfile.value = profile
          CalibrationTarget.RIGHT_BOOT -> _rightProfile.value = profile
        }
        _progress.value = 1f
        _phase.value = CalibrationPhase.COMPLETED
        profile
      }
      else -> null
    }
  }

  fun resetWizard() {
    _phase.value = CalibrationPhase.IDLE
    _progress.value = 0f
  }

  fun ingestSample(sample: AndroidSensorSample, isAccel: Boolean, isGyro: Boolean) {
    if (_phase.value == CalibrationPhase.IDLE || _phase.value == CalibrationPhase.COMPLETED) return
    if (rawCalibrationSamples.size < 20_000) {
      rawCalibrationSamples.add(sample)
    }
    if (sample.values.size < 3) return
    val xyz = floatArrayOf(sample.values[0], sample.values[1], sample.values[2])
    when (_phase.value) {
      CalibrationPhase.STATIONARY_UPRIGHT -> {
        if (isAccel) stationaryAccel.add(xyz)
        if (isGyro) stationaryGyro.add(xyz)
      }
      CalibrationPhase.GUIDED_PITCH_ROTATION -> if (isGyro) pitchGyro.add(xyz)
      CalibrationPhase.GUIDED_ROLL_ROTATION -> if (isGyro) rollGyro.add(xyz)
      else -> Unit
    }
  }

  /**
   * Computes sensor-to-body rotation matrix R where body frame is:
   *  X = forward, Y = left, Z = upward (right-handed).
   */
  fun computeProfile(
    target: CalibrationTarget,
    mountingLocation: String,
    phoneOrientation: String,
    mountingNotes: String,
    utcMs: Long,
    monotonicNs: Long,
    externalAccel: List<FloatArray> = stationaryAccel,
    externalGyro: List<FloatArray> = stationaryGyro,
    externalPitchGyro: List<FloatArray> = pitchGyro
  ): CalibrationProfile {
    val gMean = meanVector(externalAccel, floatArrayOf(0f, 0f, 9.81f))
    val gyroBias = meanVector(externalGyro, floatArrayOf(0f, 0f, 0f))

    // Z_body (upward) aligns with measured stationary specific force (normal reaction opposing gravity)
    val zBodyInSensor = normalize(gMean)

    // Estimate Y_body (left) from dominant rotation axis during forward/back pitch excitation
    val pitchAxis = dominantAxisVector(externalPitchGyro, defaultAxis = floatArrayOf(1f, 0f, 0f))
    // Orthogonalize Y_body against Z_body
    var yBodyInSensor = subtract(pitchAxis, scale(zBodyInSensor, dot(pitchAxis, zBodyInSensor)))
    if (norm(yBodyInSensor) < 1e-3f) {
      val fallback = if (abs(zBodyInSensor[0]) < 0.9f) floatArrayOf(1f, 0f, 0f) else floatArrayOf(0f, 1f, 0f)
      yBodyInSensor = subtract(fallback, scale(zBodyInSensor, dot(fallback, zBodyInSensor)))
    }
    yBodyInSensor = normalize(yBodyInSensor)

    // Right-handed: X = Y x Z
    val xBodyInSensor = normalize(cross(yBodyInSensor, zBodyInSensor))
    val orthoY = normalize(cross(zBodyInSensor, xBodyInSensor))

    // Rows of R_sensor_to_body are the body basis axes expressed in sensor coordinates
    val matrix = listOf(
      xBodyInSensor[0], xBodyInSensor[1], xBodyInSensor[2],
      orthoY[0], orthoY[1], orthoY[2],
      zBodyInSensor[0], zBodyInSensor[1], zBodyInSensor[2]
    )
    val quat = rotationMatrixToQuaternion(matrix)

    val stdDev = computeStdDevMagnitude(externalAccel, gMean)
    val quality = when {
      externalAccel.size < 20 -> CalibrationQuality.POOR
      stdDev < 0.15f && norm(gMean) in 8.5f..11.0f -> CalibrationQuality.GOOD
      stdDev < 0.5f -> CalibrationQuality.FAIR
      else -> CalibrationQuality.POOR
    }

    return CalibrationProfile(
      target = target,
      mountingLocation = mountingLocation,
      phoneOrientation = phoneOrientation,
      rotationMatrixRowMajor = matrix,
      quaternionWxyz = quat,
      gyroBias = listOf(gyroBias[0], gyroBias[1], gyroBias[2]),
      gravityBaseline = listOf(gMean[0], gMean[1], gMean[2]),
      stationaryStdDev = stdDev,
      calibrationQuality = quality,
      calibrationTimestampUtcMs = utcMs,
      calibrationMonotonicNs = monotonicNs,
      mountingNotes = mountingNotes
    )
  }

  fun setProfile(profile: CalibrationProfile) {
    when (profile.target) {
      CalibrationTarget.TORSO -> _torsoProfile.value = profile
      CalibrationTarget.LEFT_BOOT -> _leftProfile.value = profile
      CalibrationTarget.RIGHT_BOOT -> _rightProfile.value = profile
    }
  }

  private fun meanVector(samples: List<FloatArray>, fallback: FloatArray): FloatArray {
    if (samples.isEmpty()) return fallback
    var sx = 0f
    var sy = 0f
    var sz = 0f
    for (s in samples) {
      sx += s[0]
      sy += s[1]
      sz += s[2]
    }
    val n = samples.size.toFloat()
    return floatArrayOf(sx / n, sy / n, sz / n)
  }

  private fun dominantAxisVector(samples: List<FloatArray>, defaultAxis: FloatArray): FloatArray {
    if (samples.isEmpty()) return defaultAxis
    var sx = 0f
    var sy = 0f
    var sz = 0f
    for (s in samples) {
      sx += abs(s[0])
      sy += abs(s[1])
      sz += abs(s[2])
    }
    val v = floatArrayOf(sx, sy, sz)
    return if (norm(v) < 1e-4f) defaultAxis else normalize(v)
  }

  private fun computeStdDevMagnitude(samples: List<FloatArray>, mean: FloatArray): Float {
    if (samples.isEmpty()) return 999f
    var sumSq = 0f
    for (s in samples) {
      val dx = s[0] - mean[0]
      val dy = s[1] - mean[1]
      val dz = s[2] - mean[2]
      sumSq += dx * dx + dy * dy + dz * dz
    }
    return sqrt(sumSq / samples.size)
  }

  private fun norm(v: FloatArray): Float = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])
  private fun normalize(v: FloatArray): FloatArray {
    val n = norm(v).coerceAtLeast(1e-6f)
    return floatArrayOf(v[0] / n, v[1] / n, v[2] / n)
  }

  private fun dot(a: FloatArray, b: FloatArray): Float = a[0] * b[0] + a[1] * b[1] + a[2] * b[2]
  private fun scale(a: FloatArray, s: Float): FloatArray = floatArrayOf(a[0] * s, a[1] * s, a[2] * s)
  private fun subtract(a: FloatArray, b: FloatArray): FloatArray = floatArrayOf(a[0] - b[0], a[1] - b[1], a[2] - b[2])
  private fun cross(a: FloatArray, b: FloatArray): FloatArray = floatArrayOf(
    a[1] * b[2] - a[2] * b[1],
    a[2] * b[0] - a[0] * b[2],
    a[0] * b[1] - a[1] * b[0]
  )

  private fun rotationMatrixToQuaternion(m: List<Float>): List<Float> {
    val m00 = m[0]; val m01 = m[1]; val m02 = m[2]
    val m10 = m[3]; val m11 = m[4]; val m12 = m[5]
    val m20 = m[6]; val m21 = m[7]; val m22 = m[8]
    val tr = m00 + m11 + m22
    return if (tr > 0f) {
      val s = sqrt(tr + 1f) * 2f
      listOf(0.25f * s, (m21 - m12) / s, (m02 - m20) / s, (m10 - m01) / s)
    } else if (m00 > m11 && m00 > m22) {
      val s = sqrt(1f + m00 - m11 - m22) * 2f
      listOf((m21 - m12) / s, 0.25f * s, (m01 + m10) / s, (m02 + m20) / s)
    } else if (m11 > m22) {
      val s = sqrt(1f + m11 - m00 - m22) * 2f
      listOf((m02 - m20) / s, (m01 + m10) / s, 0.25f * s, (m12 + m21) / s)
    } else {
      val s = sqrt(1f + m22 - m00 - m11) * 2f
      listOf((m10 - m01) / s, (m02 + m20) / s, (m12 + m21) / s, 0.25f * s)
    }
  }
}
