package com.example.sensors

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Independent Android torso IMU + barometer source backed by SensorManager.
 * - Preserves original SensorEvent.timestamp (ns) and SensorEvent.values (all components).
 * - Records callback arrival SystemClock.elapsedRealtimeNanos() separately.
 * - Supports hardware FIFO batching via maxReportLatencyUs and explicit flush().
 * - Completely independent from AirPods Bluetooth availability.
 */
class AndroidSensorSource(
  context: Context
) : SensorSource, SensorEventListener {

  override val sourceId: String = "android_torso_imu"
  override val sourceType: SensorSourceType = SensorSourceType.ANDROID_TORSO_IMU

  private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager

  private val _isRunning = MutableStateFlow(false)
  override val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

  private val _inventory = MutableStateFlow<List<SensorInventoryEntry>>(emptyList())
  val inventory: StateFlow<List<SensorInventoryEntry>> = _inventory.asStateFlow()

  private val _samples = MutableSharedFlow<AndroidSensorSample>(extraBufferCapacity = 2048)
  val samples: SharedFlow<AndroidSensorSample> = _samples.asSharedFlow()

  private val _latestByType = MutableStateFlow<Map<Int, AndroidSensorSample>>(emptyMap())
  val latestByType: StateFlow<Map<Int, AndroidSensorSample>> = _latestByType.asStateFlow()

  private val _streamStats = MutableStateFlow<Map<Int, StreamHealthStats>>(emptyMap())
  val streamStats: StateFlow<Map<Int, StreamHealthStats>> = _streamStats.asStateFlow()

  private val trackers = ConcurrentHashMap<Int, RateTracker>()
  private val lastAccuracy = ConcurrentHashMap<Int, Int>()
  private val activeSensors = ConcurrentHashMap<Int, Sensor>()
  private var activeConfig: SamplingConfig = SamplingConfig()
  private var sensorThread: HandlerThread? = null
  private var sensorHandler: Handler? = null
  private var startMonotonicNs: Long = 0L

  val targetSensorTypes = listOf(
    Sensor.TYPE_ACCELEROMETER,
    Sensor.TYPE_GYROSCOPE,
    Sensor.TYPE_ACCELEROMETER_UNCALIBRATED,
    Sensor.TYPE_GYROSCOPE_UNCALIBRATED,
    Sensor.TYPE_GAME_ROTATION_VECTOR,
    Sensor.TYPE_ROTATION_VECTOR,
    Sensor.TYPE_MAGNETIC_FIELD,
    Sensor.TYPE_MAGNETIC_FIELD_UNCALIBRATED,
    Sensor.TYPE_GRAVITY,
    Sensor.TYPE_LINEAR_ACCELERATION,
    Sensor.TYPE_PRESSURE
  )

  init {
    refreshInventory(SamplingConfig())
  }

  fun refreshInventory(config: SamplingConfig): List<SensorInventoryEntry> {
    val entries = targetSensorTypes.map { type ->
      val sensor = sensorManager.getDefaultSensor(type)
      val requestedHz = AndroidSensorDescriptor.requestedHzForType(type, config)
      val tracker = trackers[type]
      val actualHz = tracker?.actualHz(startMonotonicNs) ?: 0.0
      if (sensor != null) {
        SensorInventoryEntry(
          sensorType = type,
          stringType = sensor.stringType ?: "UNAVAILABLE",
          name = sensor.name ?: "UNAVAILABLE",
          vendor = sensor.vendor ?: "UNAVAILABLE",
          version = sensor.version,
          resolution = sensor.resolution,
          maximumRange = sensor.maximumRange,
          minDelayUs = sensor.minDelay,
          maxDelayUs = sensor.maxDelay,
          fifoMaxEventCount = sensor.fifoMaxEventCount,
          fifoReservedEventCount = sensor.fifoReservedEventCount,
          powerMa = sensor.power,
          isWakeUpSensor = sensor.isWakeUpSensor,
          requestedHz = requestedHz,
          actualHz = actualHz,
          lastAccuracyStatus = lastAccuracy[type],
          units = AndroidSensorDescriptor.unitsForType(type),
          coordinateConvention = if (type == Sensor.TYPE_PRESSURE) {
            "scalar_hPa"
          } else {
            "Android_hardware_sensor_frame_right_handed_X_right_Y_up_Z_out_of_screen"
          },
          available = true
        )
      } else {
        SensorInventoryEntry(
          sensorType = type,
          stringType = "UNAVAILABLE",
          name = "UNAVAILABLE (type=$type)",
          vendor = "UNAVAILABLE",
          version = -1,
          resolution = Float.NaN,
          maximumRange = Float.NaN,
          minDelayUs = -1,
          maxDelayUs = -1,
          fifoMaxEventCount = 0,
          fifoReservedEventCount = 0,
          powerMa = Float.NaN,
          isWakeUpSensor = false,
          requestedHz = requestedHz,
          actualHz = 0.0,
          lastAccuracyStatus = null,
          units = AndroidSensorDescriptor.unitsForType(type),
          coordinateConvention = "UNAVAILABLE",
          available = false
        )
      }
    }
    _inventory.value = entries
    return entries
  }

  override suspend fun start(config: SamplingConfig) {
    if (_isRunning.value) stop()
    activeConfig = config
    trackers.clear()
    activeSensors.clear()
    startMonotonicNs = SystemClock.elapsedRealtimeNanos()

    val thread = HandlerThread("ApexSensorThread").apply { start() }
    val handler = Handler(thread.looper)
    sensorThread = thread
    sensorHandler = handler

    val maxLatencyUs = config.maxBatchLatencyMs * 1000
    for (type in targetSensorTypes) {
      val requestedHz = AndroidSensorDescriptor.requestedHzForType(type, config)
      if (requestedHz <= 0) continue
      val sensor = sensorManager.getDefaultSensor(type) ?: continue
      val requestedPeriodUs = (1_000_000 / requestedHz).coerceAtLeast(sensor.minDelay.coerceAtLeast(0))
      trackers[type] = RateTracker(AndroidSensorDescriptor.csvFileNameForType(type) ?: "sensor_$type", requestedHz.toDouble())
      activeSensors[type] = sensor
      sensorManager.registerListener(this, sensor, requestedPeriodUs, maxLatencyUs, handler)
    }

    _isRunning.value = true
    refreshInventory(config)
  }

  fun flushHardwareFifo() {
    if (_isRunning.value) {
      runCatching { sensorManager.flush(this) }
    }
  }

  override suspend fun stop() {
    if (!_isRunning.value) return
    flushHardwareFifo()
    runCatching { sensorManager.unregisterListener(this) }
    sensorThread?.quitSafely()
    sensorThread = null
    sensorHandler = null
    _isRunning.value = false
    publishStatsSnapshot()
    refreshInventory(activeConfig)
  }

  override fun onSensorChanged(event: SensorEvent) {
    val arrivalNs = SystemClock.elapsedRealtimeNanos()
    val eventTsNs = event.timestamp
    val valuesCopy = event.values.copyOf()
    val sample = AndroidSensorSample(
      sensorType = event.sensor.type,
      accuracy = event.accuracy,
      eventTimestampNs = eventTsNs,
      arrivalElapsedNs = arrivalNs,
      values = valuesCopy
    )
    lastAccuracy[event.sensor.type] = event.accuracy
    trackers[event.sensor.type]?.record(eventTsNs)
    _samples.tryEmit(sample)

    val currentMap = _latestByType.value.toMutableMap()
    currentMap[event.sensor.type] = sample
    _latestByType.value = currentMap
  }

  override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) {
    lastAccuracy[sensor.type] = accuracy
  }

  fun publishStatsSnapshot(): Map<Int, StreamHealthStats> {
    val nowNs = SystemClock.elapsedRealtimeNanos()
    val uptimeMs = if (startMonotonicNs > 0L) (nowNs - startMonotonicNs) / 1_000_000L else 0L
    val stats = trackers.mapValues { (type, tracker) ->
      tracker.snapshot(
        isAvailable = activeSensors.containsKey(type),
        isActive = _isRunning.value && activeSensors.containsKey(type),
        uptimeMs = uptimeMs
      )
    }
    _streamStats.value = stats
    refreshInventory(activeConfig)
    return stats
  }
}

internal class RateTracker(
  private val streamName: String,
  private val requestedHz: Double
) {
  private val count = AtomicLong(0)
  private var lastTsNs: Long = -1L
  private var firstTsNs: Long = -1L
  private var duplicateCount: Long = 0L
  private var gapCount: Long = 0L
  private var longestGapMs: Double = 0.0
  private var intervalSumMs: Double = 0.0
  private val intervalWindow = ArrayDeque<Double>(512)

  @Synchronized
  fun record(tsNs: Long) {
    val c = count.incrementAndGet()
    if (firstTsNs < 0L) firstTsNs = tsNs
    if (lastTsNs >= 0L) {
      if (tsNs == lastTsNs) {
        duplicateCount++
      } else if (tsNs > lastTsNs) {
        val dtMs = (tsNs - lastTsNs) / 1_000_000.0
        intervalSumMs += dtMs
        if (intervalWindow.size >= 512) intervalWindow.removeFirst()
        intervalWindow.addLast(dtMs)
        val expectedMs = if (requestedHz > 0.0) 1000.0 / requestedHz else 20.0
        if (dtMs > expectedMs * 3.0 && dtMs > 50.0) {
          gapCount++
          if (dtMs > longestGapMs) longestGapMs = dtMs
        }
      }
    }
    lastTsNs = tsNs
  }

  @Synchronized
  fun actualHz(fallbackStartNs: Long): Double {
    val n = count.get()
    if (n < 2) return 0.0
    val spanNs = (lastTsNs - firstTsNs).takeIf { it > 0L } ?: return 0.0
    return (n - 1) * 1_000_000_000.0 / spanNs
  }

  @Synchronized
  fun snapshot(isAvailable: Boolean, isActive: Boolean, uptimeMs: Long): StreamHealthStats {
    val n = count.get()
    val sorted = intervalWindow.sorted()
    val meanMs = if (n > 1) intervalSumMs / (n - 1) else 0.0
    val medianMs = if (sorted.isNotEmpty()) sorted[sorted.size / 2] else 0.0
    val expectedMs = if (requestedHz > 0.0) 1000.0 / requestedHz else medianMs
    val jitters = sorted.map { kotlin.math.abs(it - expectedMs) }.sorted()
    val p95 = if (jitters.isNotEmpty()) jitters[((jitters.size - 1) * 0.95).toInt()] else 0.0
    val p99 = if (jitters.isNotEmpty()) jitters[((jitters.size - 1) * 0.99).toInt()] else 0.0
    val hz = actualHz(0L)
    val expectedSamples = if (uptimeMs > 0 && requestedHz > 0) ((uptimeMs / 1000.0) * requestedHz).toLong() else n
    val missing = (expectedSamples - n).coerceAtLeast(0L)
    return StreamHealthStats(
      streamName = streamName,
      isAvailable = isAvailable,
      isActive = isActive,
      requestedHz = requestedHz,
      actualHz = hz,
      sampleCount = n,
      meanIntervalMs = meanMs,
      medianIntervalMs = medianMs,
      p95JitterMs = p95,
      p99JitterMs = p99,
      missingEstimate = missing,
      duplicateCount = duplicateCount,
      dataGapCount = gapCount,
      longestGapMs = longestGapMs,
      packetErrors = 0L,
      uptimeMs = uptimeMs
    )
  }
}
