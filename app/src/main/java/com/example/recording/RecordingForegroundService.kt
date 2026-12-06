package com.example.recording

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.example.ApexSkiApplication
import com.example.MainActivity
import com.example.R
import com.example.diagnostics.UsbDiagnostics
import com.example.protocol.EarbudSide
import com.example.synchronization.ClockAnchorReason
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Foreground service keeping IMU, barometer, and AirPods acquisition alive with screen off.
 * Scopes PARTIAL_WAKE_LOCK strictly to active recording and monitors battery/clock changes.
 */
class RecordingForegroundService : Service() {

  companion object {
    const val CHANNEL_ID = "apex_ski_recording_channel"
    const val NOTIFICATION_ID = 4101
    private const val ERROR_CHANNEL_ID = "apex_ski_recording_errors"
    private const val ERROR_NOTIFICATION_ID = 4102
    private const val GUARDIAN_CHANNEL_ID = "apex_ski_guardian"
    private const val GUARDIAN_NOTIFICATION_ID = 4103
    private const val HEARTBEAT_MS = 5 * 60 * 1000L
    private const val SOURCE_GRACE_MS = 20_000L
    const val ACTION_START = "com.example.action.START_RECORDING_SERVICE"
    const val ACTION_STOP = "com.example.action.STOP_RECORDING_SERVICE"
  }

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  private var wakeLock: PowerManager.WakeLock? = null
  private var monitorJob: Job? = null
  private var systemReceiver: BroadcastReceiver? = null

  private val app: ApexSkiApplication
    get() = application as ApexSkiApplication

  override fun onCreate() {
    super.onCreate()
    createNotificationChannel()
    registerSystemReceivers()
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    if (intent == null && !app.sessionRecorder.state.value.isRecording) {
      stopSelf(startId)
      return START_NOT_STICKY
    }
    if (intent?.action == ACTION_STOP) {
      scope.launch {
        app.sessionRecorder.stopSession().exceptionOrNull()?.let { notifyRecordingError() }
        stopSelf()
      }
      return START_NOT_STICKY
    }

    val notification = buildNotification(app.sessionRecorder.state.value)
    val fgsTypes = computeForegroundServiceTypes()
    ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsTypes)

    acquireWakeLock()
    startMonitoringLoop()
    return START_STICKY
  }

  private fun computeForegroundServiceTypes(): Int {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
      return 0
    }
    var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
    if (app.connectionManager.hasBluetoothPermissions()) {
      types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
    }
    return types
  }

  private fun acquireWakeLock() {
    if (wakeLock?.isHeld == true) return
    val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ApexSki:ImuRecorderWakeLock").apply {
      setReferenceCounted(false)
      acquire(12 * 60 * 60 * 1000L) // Safety ceiling 12h, explicitly released in onDestroy
    }
  }

  private fun startMonitoringLoop() {
    monitorJob?.cancel()
    monitorJob = scope.launch {
      var ticks = 0
      var lastHeartbeat = SystemClock.elapsedRealtime()
      var resumedAt = lastHeartbeat
      var wasPaused = false
      var previousInteractive: Boolean? = null
      var lastIssue: String? = null
      val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
      val power = getSystemService(Context.POWER_SERVICE) as PowerManager
      while (isActive) {
        val state = app.sessionRecorder.state.value
        if (state.recordingError != null) {
          notifyRecordingError()
          stopSelf()
          break
        }
        nm.notify(NOTIFICATION_ID, buildNotification(state))
        val nowMs = SystemClock.elapsedRealtime()
        if (state.isPaused) {
          if (!wasPaused) {
            wakeLock?.let { if (it.isHeld) it.release() }
            nm.cancel(GUARDIAN_NOTIFICATION_ID)
          }
          wasPaused = true
        } else if (state.isRecording && !state.isFinalizing) {
          if (wasPaused) {
            acquireWakeLock()
            resumedAt = nowMs
            lastHeartbeat = nowMs
            lastIssue = null
            wasPaused = false
          }
          val health = sampleBatteryAndHealth(state)
          val interactive = power.isInteractive
          if (interactive != previousInteractive || ticks % 15 == 0) {
            UsbDiagnostics.record("device_power") {
              mapOf(
                "session_id" to state.activeSessionId, "screen_interactive" to interactive,
                "power_save_mode" to power.isPowerSaveMode, "device_idle" to power.isDeviceIdleMode,
                "battery_percent" to health.phoneBatteryPercent, "charging_state" to health.phoneChargingState,
                "phone_temperature_c" to health.phoneBatteryTempC,
                "airpod_left_percent" to health.airPodLeftBatteryPercent,
                "airpod_right_percent" to health.airPodRightBatteryPercent
              )
            }
            previousInteractive = interactive
          }
          if (ticks % 15 == 0) {
            app.sessionRecorder.recordClockAnchor(ClockAnchorReason.PERIODIC)
            app.sessionRecorder.recordBatteryHealth(health)
          }
          if (state.availableStorageBytes in 1 until (64L * 1024 * 1024)) {
            val saved = app.sessionRecorder.stopSession().isSuccess
            postGuardian("Spazio quasi esaurito", if (saved) "Sessione chiusa. Da fermo, esporta i dati e libera spazio."
              else "Registrazione interrotta. Da fermo, controlla il recupero della sessione.")
            stopSelf()
            break
          }
          val issue = guardianIssue(state, health, nowMs, nowMs - resumedAt >= SOURCE_GRACE_MS)
          if (issue != null && issue != lastIssue) {
            postGuardian("Controlla la registrazione", issue)
            app.sessionRecorder.addMarker(SessionMarkerType.HEALTH_WARNING, issue)
          } else if (issue == null && (lastIssue != null || nowMs - lastHeartbeat >= HEARTBEAT_MS)) {
            val sources = if (state.expectsAirPods) "Pixel e AirPods" else "Pixel"
            postGuardian("Registrazione regolare", "$sources stanno scrivendo dati.")
            lastHeartbeat = nowMs
          }
          lastIssue = issue
        }
        if (!state.isRecording && !state.isFinalizing && ticks > 2) {
          stopSelf()
          break
        }
        ticks++
        delay(2000L)
      }
    }
  }

  private fun guardianIssue(state: RecorderLiveState, health: BatteryHealthSample, nowMs: Long, checkSources: Boolean): String? {
    val nowNs = nowMs * 1_000_000L
    fun stale(lastNs: Long) = lastNs == 0L || nowNs - lastNs > 12_000_000_000L
    val airPodBattery = listOfNotNull(health.airPodLeftBatteryPercent, health.airPodRightBatteryPercent).minOrNull()
    return when {
      state.availableStorageBytes in 1 until (512L * 1024 * 1024) -> "Spazio sotto 512 MB. Da fermo, chiudi ed esporta la sessione."
      health.phoneBatteryPercent in 0..10 -> "Pixel al ${health.phoneBatteryPercent}%. Da fermo, collega una batteria."
      checkSources && stale(state.lastPhoneWriteNs) -> "Dati Pixel assenti. Da fermo, controlla i sensori nell’app."
      checkSources && state.expectsAirPods && stale(state.lastAirPodWriteNs) ->
        "Flusso AirPods fermo. Il Pixel continua. Da fermo, controlla custodia e connessione."
      checkSources && EarbudSide.LEFT in state.expectedAirPodSides && stale(state.lastLeftWriteNs) ->
        "Flusso AirPod sinistra fermo. Da fermo, controlla la connessione."
      checkSources && EarbudSide.RIGHT in state.expectedAirPodSides && stale(state.lastRightWriteNs) ->
        "Flusso AirPod destra fermo. Da fermo, controlla la connessione."
      state.queueOverflows > 0L -> "Registrati scarti nella coda. Da fermo, controlla memoria e profilo."
      health.phoneBatteryPercent in 11..20 -> "Batteria Pixel sotto il 20%."
      airPodBattery != null && airPodBattery <= 10 -> "Batteria AirPods al $airPodBattery%. Ricarica alla prossima sosta."
      airPodBattery != null && airPodBattery <= 20 -> "Batteria AirPods sotto il 20%."
      else -> null
    }
  }

  private fun sampleBatteryAndHealth(state: RecorderLiveState): BatteryHealthSample {
    val batteryIntent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
    val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100)?.coerceAtLeast(1) ?: 100
    val pct = if (level >= 0) (level * 100) / scale else -1
    val tempTenths = batteryIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
    val tempC = if (tempTenths != Int.MIN_VALUE) tempTenths / 10.0f else null
    val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
    val chargingStr = when (status) {
      BatteryManager.BATTERY_STATUS_CHARGING -> "CHARGING"
      BatteryManager.BATTERY_STATUS_FULL -> "FULL"
      BatteryManager.BATTERY_STATUS_DISCHARGING -> "DISCHARGING"
      else -> "NOT_CHARGING"
    }

    val apBattery = app.connectionManager.aapSession.battery.value
    val btState = app.connectionManager.transportDiagnostics.value.state.name
    val availMode = app.coordinator.currentDualMode().name
    val qPct = if (state.queueCapacity > 0) state.queueDepth * 100f / state.queueCapacity else 0f

    return BatteryHealthSample(
      utcMs = System.currentTimeMillis(),
      monotonicNs = SystemClock.elapsedRealtimeNanos(),
      phoneBatteryPercent = pct,
      phoneBatteryTempC = tempC,
      phoneChargingState = chargingStr,
      airPodLeftBatteryPercent = apBattery?.leftPercent?.takeIf { it in 1..100 },
      airPodRightBatteryPercent = apBattery?.rightPercent?.takeIf { it in 1..100 },
      availableStorageBytes = state.availableStorageBytes,
      queueUtilizationPercent = qPct,
      bluetoothStatus = btState,
      streamAvailability = availMode
    )
  }

  private fun registerSystemReceivers() {
    val receiver = object : BroadcastReceiver() {
      override fun onReceive(context: Context?, intent: Intent?) {
        when (val action = intent?.action) {
          Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED -> {
            app.sessionRecorder.recordClockAnchor(ClockAnchorReason.CLOCK_CHANGE)
          }
          Intent.ACTION_SCREEN_OFF, Intent.ACTION_SCREEN_ON -> {
            val interactive = action == Intent.ACTION_SCREEN_ON
            app.isScreenInteractive.value = interactive
            UsbDiagnostics.record("screen_state") { mapOf("interactive" to interactive) }
          }
          Intent.ACTION_POWER_CONNECTED, Intent.ACTION_POWER_DISCONNECTED -> {
            UsbDiagnostics.record("power_source_changed") {
              mapOf("external_power_connected" to (action == Intent.ACTION_POWER_CONNECTED))
            }
          }
        }
      }
    }
    val filter = IntentFilter().apply {
      addAction(Intent.ACTION_TIME_CHANGED)
      addAction(Intent.ACTION_TIMEZONE_CHANGED)
      addAction(Intent.ACTION_SCREEN_OFF)
      addAction(Intent.ACTION_SCREEN_ON)
      addAction(Intent.ACTION_POWER_CONNECTED)
      addAction(Intent.ACTION_POWER_DISCONNECTED)
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
    } else {
      @Suppress("DEPRECATION")
      registerReceiver(receiver, filter)
    }
    systemReceiver = receiver
  }

  private fun buildNotification(state: RecorderLiveState): Notification {
    val openIntent = PendingIntent.getActivity(
      this,
      0,
      Intent(this, MainActivity::class.java),
      PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )
    val stopIntent = PendingIntent.getService(
      this,
      1,
      Intent(this, RecordingForegroundService::class.java).apply { action = ACTION_STOP },
      PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    val secs = state.durationMs / 1000L
    val mm = secs / 60L
    val ss = secs % 60L
    val leftLabel = app.coordinator.leftStatus.value.label
    val rightLabel = app.coordinator.rightStatus.value.label
    val accelHz = app.coordinator.androidSensorSource.streamStats.value[android.hardware.Sensor.TYPE_ACCELEROMETER]?.actualHz ?: 0.0

    val contentText = String.format(
      java.util.Locale.US,
      "%02d:%02d • Torso %.0fHz (%d) • L:%s R:%s",
      mm, ss, accelHz, state.phoneSamplesWritten, leftLabel, rightLabel
    )

    return NotificationCompat.Builder(this, CHANNEL_ID)
      .setSmallIcon(R.mipmap.ic_launcher)
      .setContentTitle("Apex Ski Recording: ${state.sessionName.ifBlank { "Active" }}")
      .setContentText(contentText)
      .setOngoing(true)
      .setOnlyAlertOnce(true)
      .setContentIntent(openIntent)
      .addAction(0, "Stop Recording", stopIntent)
      .build()
  }

  private fun createNotificationChannel() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val channel = NotificationChannel(
        CHANNEL_ID,
        "Apex Ski Telemetry Acquisition",
        NotificationManager.IMPORTANCE_LOW
      ).apply {
        description = "Persistent status during continuous scientific IMU recording"
      }
      val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
      nm.createNotificationChannel(channel)
      nm.createNotificationChannel(NotificationChannel(
        ERROR_CHANNEL_ID, "Errori registrazione Apex Ski", NotificationManager.IMPORTANCE_DEFAULT
      ))
      nm.createNotificationChannel(NotificationChannel(
        GUARDIAN_CHANNEL_ID, "Stato acquisizione Apex Ski", NotificationManager.IMPORTANCE_DEFAULT
      ))
    }
  }

  private fun notifyRecordingError() {
    postGuardian("Registrazione interrotta", "Da fermo, controlla la sessione e lo spazio disponibile nell’app.", true)
  }

  private fun postGuardian(title: String, message: String, error: Boolean = false) {
    val openIntent = PendingIntent.getActivity(
      this, 0, Intent(this, MainActivity::class.java),
      PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )
    val notification = NotificationCompat.Builder(this, if (error) ERROR_CHANNEL_ID else GUARDIAN_CHANNEL_ID)
      .setSmallIcon(R.mipmap.ic_launcher)
      .setContentTitle("Apex Ski · $title")
      .setContentText(message)
      .setContentIntent(openIntent)
      .setAutoCancel(true)
      .build()
    val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    nm.notify(if (error) ERROR_NOTIFICATION_ID else GUARDIAN_NOTIFICATION_ID, notification)
  }

  override fun onDestroy() {
    monitorJob?.cancel()
    systemReceiver?.let { runCatching { unregisterReceiver(it) } }
    wakeLock?.let { if (it.isHeld) runCatching { it.release() } }
    scope.cancel()
    super.onDestroy()
  }

  override fun onBind(intent: Intent?): IBinder? = null
}
