package com.example

import android.app.Application
import com.example.bluetooth.AirPodsConnectionManager
import com.example.calibration.CalibrationEngine
import com.example.recording.SessionRecorder
import com.example.sensors.AndroidSensorSource
import com.example.sensors.DualSensorCoordinator
import com.example.storage.ExportManager
import com.example.storage.SessionRepository
import com.example.synchronization.ClockAnchorManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

class ApexSkiApplication : Application() {

  private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

  val isScreenInteractive = MutableStateFlow(true)

  lateinit var connectionManager: AirPodsConnectionManager
    private set
  lateinit var androidSensorSource: AndroidSensorSource
    private set
  lateinit var coordinator: DualSensorCoordinator
    private set
  lateinit var calibrationEngine: CalibrationEngine
    private set
  lateinit var clockAnchorManager: ClockAnchorManager
    private set
  lateinit var exportManager: ExportManager
    private set
  lateinit var sessionRepository: SessionRepository
    private set
  lateinit var sessionRecorder: SessionRecorder
    private set

  override fun onCreate() {
    super.onCreate()
    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
      runCatching {
        org.lsposed.hiddenapibypass.HiddenApiBypass.addHiddenApiExemptions(
          "Landroid/bluetooth/BluetoothSocket;",
          "Landroid/bluetooth/BluetoothDevice;"
        )
      }
    }
    connectionManager = AirPodsConnectionManager(this)
    androidSensorSource = AndroidSensorSource(this)
    coordinator = DualSensorCoordinator(connectionManager, androidSensorSource)
    calibrationEngine = CalibrationEngine()
    clockAnchorManager = ClockAnchorManager()
    exportManager = ExportManager(this)
    sessionRepository = SessionRepository(this, exportManager)
    sessionRecorder = SessionRecorder(
      context = this,
      coordinator = coordinator,
      connectionManager = connectionManager,
      calibrationEngine = calibrationEngine,
      clockAnchorManager = clockAnchorManager,
      sessionRepository = sessionRepository,
      exportManager = exportManager
    )

    appScope.launch {
      sessionRepository.scanAndRecoverInterruptedSessions()
    }
  }
}
