package com.example.sensors

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

data class QueueOverflowRecord(
  val source: String,
  val overflowCount: Long,
  val firstMissedRawPacketIndex: Long?,
  val lastMissedRawPacketIndex: Long?,
  val firstMissedSampleIndex: Long?,
  val lastMissedSampleIndex: Long?
)

data class CounterStepSnapshot(
  val totalTransitions: Long = 0L,
  val nominalStepObserved: Int? = null,
  val discontinuityCount: Long = 0L,
  val estimatedMissingCounterSamples: Long = 0L,
  val wrapCount: Long = 0L,
  val duplicateCounterCount: Long = 0L,
  val stepHistogram: Map<Int, Long> = emptyMap()
)

data class IntervalSummary(
  val count: Long = 0L,
  val actualHz: Double = 0.0,
  val meanMs: Double = 0.0,
  val medianMs: Double = 0.0,
  val p95Ms: Double = 0.0,
  val p99Ms: Double = 0.0,
  val maxMs: Double = 0.0
)

data class PipelineMetricsSnapshot(
  // 9 independent stages
  val stage1RawSocketReads: Long = 0L,
  val stage2RawBytesReceived: Long = 0L,
  val stage3ReassembledAacpFrames: Long = 0L,
  val stage4RemoteHidInputReports: Long = 0L,
  val stage5ValidDecodedSamples: Long = 0L,
  val stage6SamplesDispatched: Long = 0L,
  val stage7SamplesAcceptedByRecorderQueue: Long = 0L,
  val stage8SamplesWrittenToStorage: Long = 0L,
  val stage9SamplesDeliveredToUi: Long = 0L,

  // Separate anomaly / loss accounting
  val recorderQueueOverflows: Long = 0L,
  val uiTelemetryDrops: Long = 0L,
  val parserErrors: Long = 0L,
  val duplicateReports: Long = 0L,
  val staleEvents: Long = 0L,
  val reconnectCount: Long = 0L,
  val storageBytesWritten: Long = 0L,
  val recordingThroughputSamplesPerSec: Double = 0.0,
  val recordingThroughputBytesPerSec: Double = 0.0,

  val hostArrivalIntervals: IntervalSummary = IntervalSummary(),
  val deviceTimestampIntervals: IntervalSummary = IntervalSummary(),
  val counterAnalysis: CounterStepSnapshot = CounterStepSnapshot(),
  val overflowBySource: Map<String, QueueOverflowRecord> = emptyMap(),
  val captureUptimeMs: Long = 0L
)

/**
 * O(1)-per-sample bounded circular interval buffer that avoids per-packet List allocations
 * or sorting on hot acquisition threads. Sorting only occurs when snapshot() is requested (~1 Hz).
 */
class CircularIntervalTracker(
  private val capacity: Int = 512,
  private val expectedIntervalMs: Double = 10.0
) {
  private val ring = DoubleArray(capacity)
  private var writeIdx = 0
  private var filled = 0
  private var count = 0L
  private var firstTsNs = -1L
  private var lastTsNs = -1L
  private var sumMs = 0.0
  private var maxMs = 0.0
  private var gapCount = 0L
  private var longestGapMs = 0.0
  private var dupCount = 0L
  private val scratch = DoubleArray(capacity)
  private val jitterScratch = DoubleArray(capacity)

  @Synchronized
  fun reset() {
    writeIdx = 0
    filled = 0
    count = 0L
    firstTsNs = -1L
    lastTsNs = -1L
    sumMs = 0.0
    maxMs = 0.0
    gapCount = 0L
    longestGapMs = 0.0
    dupCount = 0L
  }

  @Synchronized
  fun record(tsNs: Long) {
    count++
    if (firstTsNs < 0L) firstTsNs = tsNs
    if (lastTsNs >= 0L) {
      if (tsNs == lastTsNs) {
        dupCount++
      } else if (tsNs > lastTsNs) {
        val dtMs = (tsNs - lastTsNs) / 1_000_000.0
        sumMs += dtMs
        if (dtMs > maxMs) maxMs = dtMs
        ring[writeIdx] = dtMs
        writeIdx = (writeIdx + 1) % capacity
        if (filled < capacity) filled++
        if (dtMs > expectedIntervalMs * 3.0 && dtMs > 40.0) {
          gapCount++
          if (dtMs > longestGapMs) longestGapMs = dtMs
        }
      }
    }
    lastTsNs = tsNs
  }

  @Synchronized
  fun currentActualHz(): Double {
    if (count < 2L) return 0.0
    val span = lastTsNs - firstTsNs
    if (span <= 0L) return 0.0
    return (count - 1L) * 1_000_000_000.0 / span.toDouble()
  }

  @Synchronized
  fun snapshotInterval(): IntervalSummary {
    if (count == 0L) return IntervalSummary()
    val hz = currentActualHz()
    val mean = if (count > 1L) sumMs / (count - 1L) else 0.0
    if (filled == 0) {
      return IntervalSummary(count = count, actualHz = hz, meanMs = mean, maxMs = maxMs)
    }
    System.arraycopy(ring, 0, scratch, 0, filled)
    scratch.sort(0, filled)
    val median = scratch[filled / 2]
    val p95 = scratch[((filled - 1) * 0.95).toInt()]
    val p99 = scratch[((filled - 1) * 0.99).toInt()]
    return IntervalSummary(
      count = count,
      actualHz = hz,
      meanMs = mean,
      medianMs = median,
      p95Ms = p95,
      p99Ms = p99,
      maxMs = maxMs
    )
  }

  @Synchronized
  fun snapshotHealth(
    streamName: String,
    requestedHz: Double,
    isAvailable: Boolean,
    isActive: Boolean,
    uptimeMs: Long,
    packetErrors: Long = 0L
  ): StreamHealthStats {
    val summary = snapshotInterval()
    val expectedMs = if (requestedHz > 0.0) 1000.0 / requestedHz else summary.medianMs
    val p95J: Double
    val p99J: Double
    if (filled > 0) {
      for (i in 0 until filled) {
        jitterScratch[i] = abs(ring[i] - expectedMs)
      }
      jitterScratch.sort(0, filled)
      p95J = jitterScratch[((filled - 1) * 0.95).toInt()]
      p99J = jitterScratch[((filled - 1) * 0.99).toInt()]
    } else {
      p95J = 0.0
      p99J = 0.0
    }
    val expectedSamples = if (uptimeMs > 0 && requestedHz > 0) ((uptimeMs / 1000.0) * requestedHz).toLong() else count
    val missing = (expectedSamples - count).coerceAtLeast(0L)
    return StreamHealthStats(
      streamName = streamName,
      isAvailable = isAvailable,
      isActive = isActive,
      requestedHz = requestedHz,
      actualHz = summary.actualHz,
      sampleCount = count,
      meanIntervalMs = summary.meanMs,
      medianIntervalMs = summary.medianMs,
      p95JitterMs = p95J,
      p99JitterMs = p99J,
      maxIntervalMs = maxMs,
      missingEstimate = missing,
      duplicateCount = dupCount,
      dataGapCount = gapCount,
      longestGapMs = longestGapMs,
      packetErrors = packetErrors,
      uptimeMs = uptimeMs,
      lastSampleArrivalNs = lastTsNs.coerceAtLeast(0L)
    )
  }
}

/**
 * Tracks AirPods devmotion6 u16 counter steps at offset [54..55] without assuming fixed +4 increments.
 * Infers the dominant step (e.g. +2 observed in AirPods 3 100Hz captures vs +4) empirically and logs
 * discontinuities and wraps.
 */
class DeviceCounterTracker {
  private var lastCounter: Int? = null
  private var lastSegment: Int = -1
  private var totalTransitions = 0L
  private var wrapCount = 0L
  private var dupCount = 0L
  private var discontinuityCount = 0L
  private var estimatedMissing = 0L
  private val stepCounts = HashMap<Int, Long>(16)

  @Synchronized
  fun reset() {
    lastCounter = null
    lastSegment = -1
    totalTransitions = 0L
    wrapCount = 0L
    dupCount = 0L
    discontinuityCount = 0L
    estimatedMissing = 0L
    stepCounts.clear()
  }

  @Synchronized
  fun record(counterU16: Int?, segmentId: Int): Boolean {
    if (counterU16 == null) return false
    if (segmentId != lastSegment) {
      lastSegment = segmentId
      lastCounter = counterU16
      return false
    }
    val prev = lastCounter
    lastCounter = counterU16
    if (prev == null) return false

    totalTransitions++
    if (counterU16 == prev) {
      dupCount++
      stepCounts[0] = (stepCounts[0] ?: 0L) + 1L
      return true // duplicate counter
    }

    val delta = if (counterU16 > prev) {
      counterU16 - prev
    } else {
      wrapCount++
      (65536 - prev) + counterU16
    }

    stepCounts[delta] = (stepCounts[delta] ?: 0L) + 1L

    // Dominant positive step (exclude 0)
    val nominalStep = stepCounts.entries
      .filter { it.key in 1..16 }
      .maxByOrNull { it.value }
      ?.key ?: delta.coerceIn(1, 8)

    if (delta > nominalStep && nominalStep > 0) {
      discontinuityCount++
      val skipped = ((delta - nominalStep) / nominalStep).coerceAtLeast(1)
      estimatedMissing += skipped
    }
    return false
  }

  @Synchronized
  fun snapshot(): CounterStepSnapshot {
    val dominant = stepCounts.entries
      .filter { it.key > 0 }
      .maxByOrNull { it.value }
      ?.key
    return CounterStepSnapshot(
      totalTransitions = totalTransitions,
      nominalStepObserved = dominant,
      discontinuityCount = discontinuityCount,
      estimatedMissingCounterSamples = estimatedMissing,
      wrapCount = wrapCount,
      duplicateCounterCount = dupCount,
      stepHistogram = stepCounts.toMap()
    )
  }
}

/**
 * Atomic 9-stage acquisition instrumentation shared across Bluetooth transport, AapSession,
 * DualSensorCoordinator, SessionRecorder, and UI telemetry.
 */
class AcquisitionPipelineMetrics {
  val stage1RawSocketReads = AtomicLong(0)
  val stage2RawBytesReceived = AtomicLong(0)
  val stage3ReassembledAacpFrames = AtomicLong(0)
  val stage4RemoteHidInputReports = AtomicLong(0)
  val stage5ValidDecodedSamples = AtomicLong(0)
  val stage6SamplesDispatched = AtomicLong(0)
  val stage7SamplesAcceptedByRecorderQueue = AtomicLong(0)
  val stage8SamplesWrittenToStorage = AtomicLong(0)
  val stage9SamplesDeliveredToUi = AtomicLong(0)

  val recorderQueueOverflows = AtomicLong(0)
  val uiTelemetryDrops = AtomicLong(0)
  val parserErrors = AtomicLong(0)
  val duplicateReports = AtomicLong(0)
  val staleEvents = AtomicLong(0)
  val reconnectCount = AtomicLong(0)
  val storageBytesWritten = AtomicLong(0)

  private val overflowMap = ConcurrentHashMap<String, QueueOverflowRecord>()
  val hostIntervalTracker = CircularIntervalTracker(capacity = 512, expectedIntervalMs = 10.0)
  val deviceIntervalTracker = CircularIntervalTracker(capacity = 512, expectedIntervalMs = 10.0)
  val counterTracker = DeviceCounterTracker()

  @Volatile
  var startMonotonicNs: Long = 0L

  fun resetAll(nowMonoNs: Long) {
    startMonotonicNs = nowMonoNs
    stage1RawSocketReads.set(0)
    stage2RawBytesReceived.set(0)
    stage3ReassembledAacpFrames.set(0)
    stage4RemoteHidInputReports.set(0)
    stage5ValidDecodedSamples.set(0)
    stage6SamplesDispatched.set(0)
    stage7SamplesAcceptedByRecorderQueue.set(0)
    stage8SamplesWrittenToStorage.set(0)
    stage9SamplesDeliveredToUi.set(0)
    recorderQueueOverflows.set(0)
    uiTelemetryDrops.set(0)
    parserErrors.set(0)
    duplicateReports.set(0)
    staleEvents.set(0)
    reconnectCount.set(0)
    storageBytesWritten.set(0)
    overflowMap.clear()
    hostIntervalTracker.reset()
    deviceIntervalTracker.reset()
    counterTracker.reset()
  }

  fun recordRecorderOverflow(
    source: String,
    rawPacketIndex: Long?,
    sampleIndex: Long?
  ) {
    recorderQueueOverflows.incrementAndGet()
    overflowMap.compute(source) { _, existing ->
      if (existing == null) {
        QueueOverflowRecord(
          source = source,
          overflowCount = 1L,
          firstMissedRawPacketIndex = rawPacketIndex,
          lastMissedRawPacketIndex = rawPacketIndex,
          firstMissedSampleIndex = sampleIndex,
          lastMissedSampleIndex = sampleIndex
        )
      } else {
        existing.copy(
          overflowCount = existing.overflowCount + 1L,
          firstMissedRawPacketIndex = existing.firstMissedRawPacketIndex ?: rawPacketIndex,
          lastMissedRawPacketIndex = rawPacketIndex ?: existing.lastMissedRawPacketIndex,
          firstMissedSampleIndex = existing.firstMissedSampleIndex ?: sampleIndex,
          lastMissedSampleIndex = sampleIndex ?: existing.lastMissedSampleIndex
        )
      }
    }
  }

  fun snapshot(nowMonotonicNs: Long): PipelineMetricsSnapshot {
    val uptimeMs = if (startMonotonicNs > 0L && nowMonotonicNs > startMonotonicNs) {
      (nowMonotonicNs - startMonotonicNs) / 1_000_000L
    } else 0L
    val written = stage8SamplesWrittenToStorage.get()
    val bytes = storageBytesWritten.get()
    val secs = uptimeMs / 1000.0
    return PipelineMetricsSnapshot(
      stage1RawSocketReads = stage1RawSocketReads.get(),
      stage2RawBytesReceived = stage2RawBytesReceived.get(),
      stage3ReassembledAacpFrames = stage3ReassembledAacpFrames.get(),
      stage4RemoteHidInputReports = stage4RemoteHidInputReports.get(),
      stage5ValidDecodedSamples = stage5ValidDecodedSamples.get(),
      stage6SamplesDispatched = stage6SamplesDispatched.get(),
      stage7SamplesAcceptedByRecorderQueue = stage7SamplesAcceptedByRecorderQueue.get(),
      stage8SamplesWrittenToStorage = written,
      stage9SamplesDeliveredToUi = stage9SamplesDeliveredToUi.get(),
      recorderQueueOverflows = recorderQueueOverflows.get(),
      uiTelemetryDrops = uiTelemetryDrops.get(),
      parserErrors = parserErrors.get(),
      duplicateReports = duplicateReports.get(),
      staleEvents = staleEvents.get(),
      reconnectCount = reconnectCount.get(),
      storageBytesWritten = bytes,
      recordingThroughputSamplesPerSec = if (secs > 0.1) written / secs else 0.0,
      recordingThroughputBytesPerSec = if (secs > 0.1) bytes / secs else 0.0,
      hostArrivalIntervals = hostIntervalTracker.snapshotInterval(),
      deviceTimestampIntervals = deviceIntervalTracker.snapshotInterval(),
      counterAnalysis = counterTracker.snapshot(),
      overflowBySource = overflowMap.toMap(),
      captureUptimeMs = uptimeMs
    )
  }
}
