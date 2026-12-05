package com.example.bluetooth

enum class ImuStreamStatus(val label: String) {
  IDLE("Inattiva"),
  PAUSED("In pausa"),
  WAITING_FOR_SERVICE("In attesa del servizio"),
  WAITING_FOR_SAMPLES("In attesa dei campioni"),
  LIVE("Campioni in arrivo"),
  STALE("Flusso interrotto"),
  RECOVERING("Recupero in corso"),
  UNAVAILABLE("Flusso non disponibile")
}

/** Accessed only under the packet dispatch lock. */
internal class ImuRecovery {
  private var segment = -1
  private var armedAt: Long? = null
  private var latestSample: Long? = null
  private var recoveryAt: Long? = null

  fun reset() {
    segment = -1
    armedAt = null
    latestSample = null
    recoveryAt = null
  }

  fun arm(sensorSegment: Int, now: Long) {
    if (sensorSegment != segment) {
      reset()
      segment = sensorSegment
      armedAt = now
    }
  }

  fun observe(sensorSegment: Int, arrival: Long) {
    arm(sensorSegment, arrival)
    latestSample = arrival
    recoveryAt = null
  }

  fun startRecovery(now: Long, manual: Boolean = false): Boolean {
    val since = latestSample ?: armedAt ?: return false
    if (latestSample != null && now - since < STALE_NS) return false
    val lastRecovery = recoveryAt
    if (lastRecovery != null && (!manual || now - lastRecovery < RECOVERY_NS)) return false
    if (!manual && now - since < RECOVERY_NS) return false
    recoveryAt = now
    return true
  }

  fun status(now: Long, hasService: Boolean): ImuStreamStatus {
    latestSample?.let { if (now - it < STALE_NS) return ImuStreamStatus.LIVE }
    recoveryAt?.let {
      return if (now - it < RECOVERY_NS) ImuStreamStatus.RECOVERING else ImuStreamStatus.UNAVAILABLE
    }
    return when {
      latestSample != null -> ImuStreamStatus.STALE
      hasService -> ImuStreamStatus.WAITING_FOR_SAMPLES
      else -> ImuStreamStatus.WAITING_FOR_SERVICE
    }
  }

  private companion object {
    const val STALE_NS = 2_000_000_000L
    const val RECOVERY_NS = 6_000_000_000L
  }
}
