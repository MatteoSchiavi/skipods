package com.example.synchronization

import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs

enum class ClockAnchorReason {
  SESSION_START,
  PERIODIC,
  CLOCK_CHANGE,
  SOURCE_CHANGE,
  PAUSE,
  RESUME,
  SESSION_END
}

data class ClockAnchor(
  val anchorIndex: Long,
  val segmentId: Int,
  val monotonicBeforeNs: Long,
  val utcMs: Long,
  val monotonicAfterNs: Long,
  val estimatedUncertaintyNs: Long,
  val reason: ClockAnchorReason
)

/**
 * Captures periodic monotonic-to-UTC clock anchors without mutating or interpolating raw data.
 * Uses SystemClock.elapsedRealtimeNanos() as primary host monotonic clock.
 */
class ClockAnchorManager(
  private val monotonicClockNs: () -> Long = { SystemClock.elapsedRealtimeNanos() },
  private val utcClockMs: () -> Long = { System.currentTimeMillis() }
) {
  private val _anchors = MutableStateFlow<List<ClockAnchor>>(emptyList())
  val anchors: StateFlow<List<ClockAnchor>> = _anchors.asStateFlow()

  private var counter = 0L
  private var lastOffsetNs: Long? = null

  fun reset() {
    counter = 0L
    lastOffsetNs = null
    _anchors.value = emptyList()
  }

  /**
   * Takes a bracketed UTC measurement between two monotonic reads to bound read uncertainty.
   * Returns pair of (anchor, detectedClockJumpMs or null).
   */
  @Synchronized
  fun recordAnchor(segmentId: Int, reason: ClockAnchorReason): Pair<ClockAnchor, Long?> {
    val before = monotonicClockNs()
    val utc = utcClockMs()
    val after = monotonicClockNs()
    val bracketNs = (after - before).coerceAtLeast(0L)
    // Add 500_000 ns (0.5 ms) baseline granularity uncertainty because System.currentTimeMillis() has 1 ms resolution
    val uncertaintyNs = bracketNs / 2L + 500_000L

    counter += 1L
    val anchor = ClockAnchor(
      anchorIndex = counter,
      segmentId = segmentId,
      monotonicBeforeNs = before,
      utcMs = utc,
      monotonicAfterNs = after,
      estimatedUncertaintyNs = uncertaintyNs,
      reason = reason
    )

    val midMono = before + bracketNs / 2L
    val currentOffsetNs = utc * 1_000_000L - midMono
    var jumpMs: Long? = null
    val prev = lastOffsetNs
    if (prev != null && abs(currentOffsetNs - prev) > 5_000_000L) {
      jumpMs = (currentOffsetNs - prev) / 1_000_000L
    }
    lastOffsetNs = currentOffsetNs
    _anchors.value = _anchors.value + anchor
    return anchor to jumpMs
  }
}
