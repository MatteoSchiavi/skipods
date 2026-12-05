package com.example.sensors

import com.example.diagnostics.UsbDiagnostics

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener2
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Independent Android torso IMU + barometer source backed by SensorManager.
 * - Preserves original SensorEvent.timestamp (ns) and SensorEvent.values (all components).
 * - Records callback arrival SystemClock.elapsedRealtimeNanos() separately.
 * - Supports hardware FIFO batching via maxReportLatencyUs and explicit flush().
 * - Uses O(1) circular trackers without per-sample sorting and forwards samples directly to an
 *   overflow-checked recorder sink when registered.
 * - Completely independent from AirPods Bluetooth availability.
 */
class AndroidSensorSource(
  context: Context
) : SensorSource, SensorEventListener2 {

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

  val uiSampleDrops = AtomicLong(0)
  val totalPhoneSamplesDispatched = AtomicLong(0)

  @Volatile
  var onSampleForRecorder: ((AndroidSensorSample, Long) -> Unit)? = null

  @Volatile
  var onSampleForUi: ((AndroidSensorSample) -> Unit)? = null

  private val trackers = ConcurrentHashMap<Int, RateTracker>()
  private val lastAccuracy = ConcurrentHashMap<Int, Int>()
  private val activeSensors = ConcurrentHashMap<Int, Sensor>()
  private val perSensorIndex = ConcurrentHashMap<Int, AtomicLong>()
  private var activeConfig: SamplingConfig = SamplingConfig()
  private var sensorThread: HandlerThread? = null
  private var sensorHandler: Handler? = null
  private var startMonotonicNs: Long = 0L
  private val flushLock = Any()
  private var pendingFlush: Pair<MutableSet<Sensor>, CompletableDeferred<Unit>>? = null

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
    perSensorIndex.clear()
    uiSampleDrops.set(0)
    totalPhoneSamplesDispatched.set(0)
    startMonotonicNs = SystemClock.elapsedRealtimeNanos()

    val thread = HandlerThread("ApexSensorThread").apply { start() }
    val handler = Handler(thread.looper)
    sensorThread = thread
    sensorHandler = handler

    val maxLatencyUs = config.maxBatchLatencyMs * 1000
    for (type in targetSensorTypes) {
      val requestedHz = AndroidSensorDescriptor.requestedHzForType(type, config)
      if (requestedHz <= 0) continue
      val sensor = sensorManager.getDefaultSensor(type)
      if (sensor == null) {
        UsbDiagnostics.record("android_sensor_missing") { mapOf("sensor_type" to type, "requested_hz" to requestedHz) }
        continue
      }
      val requestedPeriodUs = (1_000_000 / requestedHz).coerceAtLeast(sensor.minDelay.coerceAtLeast(0))
      trackers[type] = RateTracker(AndroidSensorDescriptor.csvFileNameForType(type) ?: "sensor_$type", requestedHz.toDouble())
      activeSensors[type] = sensor
      perSensorIndex[type] = AtomicLong(0)
      val registered = sensorManager.registerListener(this, sensor, requestedPeriodUs, maxLatencyUs, handler)
      UsbDiagnostics.record("android_sensor_registration") { mapOf(
        "sensor_type" to type, "name" to sensor.name, "requested_hz" to requestedHz,
        "registered" to registered, "batch_latency_us" to maxLatencyUs,
        "fifo_max_events" to sensor.fifoMaxEventCount, "wake_up_sensor" to sensor.isWakeUpSensor
      ) }
      if (!registered) {
        activeSensors.remove(type)
        trackers.remove(type)
        perSensorIndex.remove(type)
      }
    }

    _isRunning.value = true
    refreshInventory(config)
  }

  suspend fun flushHardwareFifo(): Boolean {
    val sensors = activeSensors.values.toMutableSet()
    if (!_isRunning.value || sensors.isEmpty()) return true
    val completed = CompletableDeferred<Unit>()
    synchronized(flushLock) { pendingFlush = sensors to completed }
    return try {
      runCatching { sensorManager.flush(this) }.getOrDefault(false) &&
        withTimeoutOrNull(1000L) { completed.await(); true } == true
    } finally {
      synchronized(flushLock) { pendingFlush = null }
    }
  }

  override fun onFlushCompleted(sensor: Sensor) {
    synchronized(flushLock) {
      val (remaining, completed) = pendingFlush ?: return
      if (remaining.remove(sensor) && remaining.isEmpty()) completed.complete(Unit)
    }
  }

  override suspend fun stop() {
    if (!_isRunning.value) return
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
    val sensorType = event.sensor.type
    val sample = AndroidSensorSample(
      sensorType = sensorType,
      accuracy = event.accuracy,
      eventTimestampNs = eventTsNs,
      arrivalElapsedNs = arrivalNs,
      values = valuesCopy
    )
    lastAccuracy[sensorType] = event.accuracy
    trackers[sensorType]?.record(eventTsNs)
    val idx = perSensorIndex.getOrPut(sensorType) { AtomicLong(0) }.incrementAndGet()
    totalPhoneSamplesDispatched.incrementAndGet()

    // Dedicated recorder path (overflow-checked inside SessionRecorder)
    onSampleForRecorder?.invoke(sample, idx)

    // UI/calibration stream (checked tryEmit)
    if (!_samples.tryEmit(sample)) {
      uiSampleDrops.incrementAndGet()
    }
    onSampleForUi?.invoke(sample)

    val latest = _latestByType.value
    val previous = latest[sensorType]
    if (previous == null || arrivalNs - previous.arrivalElapsedNs >= 200_000_000L) {
      _latestByType.value = latest + (sensorType to sample)
    }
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
  private val expectedMs = if (requestedHz > 0.0) 1000.0 / requestedHz else 10.0
  private val tracker = CircularIntervalTracker(capacity = 512, expectedIntervalMs = expectedMs)

  fun reset() = tracker.reset()
  fun record(tsNs: Long) = tracker.record(tsNs)
  fun actualHz(@Suppress("UNUSED_PARAMETER") fallbackStartNs: Long): Double = tracker.currentActualHz()

  fun snapshot(
    isAvailable: Boolean,
    isActive: Boolean,
    uptimeMs: Long,
    packetErrors: Long = 0L
  ): StreamHealthStats = tracker.snapshotHealth(
    streamName = streamName,
    requestedHz = requestedHz,
    isAvailable = isAvailable,
    isActive = isActive,
    uptimeMs = uptimeMs,
    packetErrors = packetErrors
  )
}
