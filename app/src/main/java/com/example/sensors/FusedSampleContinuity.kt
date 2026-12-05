package com.example.sensors

import kotlin.math.abs

/**
 * Counts skipped sampling slots when both the device clock and sample counter agree.
 * The expected report interval is used to learn the counter step from a normal transition.
 */
internal class FusedSampleContinuity(requestedHz: Double) {
  private val requestedIntervalNs = 1_000_000_000.0 / requestedHz.coerceAtLeast(1.0)
  private var previousTime = 0L
  private var previousCounter = 0L
  private var nominalInterval = 0L
  private var nominalStep = 0L
  var missingSlots = 0L
    private set
  var gapCount = 0L
    private set

  fun breakContinuity() {
    previousTime = 0L
  }

  fun observe(timestamp: Long?, counter: Long?) {
    val time = timestamp ?: 0L
    val before = previousTime
    val oldCounter = previousCounter
    previousTime = if (counter != null) time else 0L
    previousCounter = counter ?: 0L
    if (counter == null || time <= 0L || before <= 0L) return
    if (time < before) {
      nominalInterval = 0
      nominalStep = 0
      return
    }
    val interval = time - before
    val step = (counter - oldCounter) and 0xFFFFL
    if (step == 0L || interval == 0L) return
    if (nominalStep == 0L) {
      if (abs(interval - requestedIntervalNs) <= requestedIntervalNs * 0.25 && step <= 16L) {
        nominalStep = step
        nominalInterval = interval
      }
      return
    }
    val slots = step / nominalStep
    if (slots <= 1L || step % nominalStep != 0L) return
    if (abs(interval - slots * nominalInterval.toDouble()) < nominalInterval / 2.0) {
      gapCount++
      missingSlots += slots - 1
    }
  }
}
