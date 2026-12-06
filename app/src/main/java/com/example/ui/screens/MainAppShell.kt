package com.example.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.CompassCalibration
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Sensors
import androidx.compose.material.icons.outlined.Bluetooth
import androidx.compose.material.icons.outlined.CompassCalibration
import androidx.compose.material.icons.outlined.FiberManualRecord
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Sensors
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.ui.ApexSkiViewModel
import com.example.ui.theme.AlpineMint
import com.example.ui.theme.GlacierCyan
import com.example.ui.theme.MistGray
import com.example.ui.theme.ObsidianBg
import com.example.ui.theme.ObsidianSurface

enum class ApexDestination(
  val route: String,
  val label: String,
  val filledIcon: ImageVector,
  val outlinedIcon: ImageVector
) {
  RECORD("record", "Record", Icons.Filled.FiberManualRecord, Icons.Outlined.FiberManualRecord),
  MONITOR("monitor", "Monitor", Icons.Filled.Sensors, Icons.Outlined.Sensors),
  CALIBRATE("calibrate", "Calibrate", Icons.Filled.CompassCalibration, Icons.Outlined.CompassCalibration),
  SESSIONS("sessions", "Sessions", Icons.Filled.Folder, Icons.Outlined.Folder),
  DEVICES("devices", "Lab / BT", Icons.Filled.Bluetooth, Icons.Outlined.Bluetooth)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainAppShell(
  viewModel: ApexSkiViewModel,
  modifier: Modifier = Modifier
) {
  val context = LocalContext.current
  var currentDestination by rememberSaveable { mutableStateOf(ApexDestination.RECORD) }
  BackHandler(enabled = currentDestination != ApexDestination.RECORD) {
    currentDestination = ApexDestination.RECORD
  }

  val recorderState by viewModel.recorderState.collectAsStateWithLifecycle()
  val banner by viewModel.statusBanner.collectAsStateWithLifecycle()
  val snackbarHostState = remember { SnackbarHostState() }

  LaunchedEffect(banner) {
    val msg = banner ?: return@LaunchedEffect
    snackbarHostState.showSnackbar(msg)
    viewModel.dismissBanner()
  }

  var hasBluetoothPerm by remember {
    mutableStateOf(viewModel.connectionManager.hasBluetoothPermissions())
  }

  val bluetoothPerms = remember {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
    } else {
      arrayOf(Manifest.permission.BLUETOOTH)
    }
  }

  val btPermissionLauncher = rememberLauncherForActivityResult(
    contract = ActivityResultContracts.RequestMultiplePermissions()
  ) { results ->
    hasBluetoothPerm = results.values.all { it }
    if (hasBluetoothPerm) {
      viewModel.connectionManager.refreshPairedDevices()
    }
  }

  val notifPermissionLauncher = rememberLauncherForActivityResult(
    contract = ActivityResultContracts.RequestPermission()
  ) { /* FGS still runs even if user declines notification visibility */ }

  LaunchedEffect(Unit) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      val granted = ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.POST_NOTIFICATIONS
      ) == PackageManager.PERMISSION_GRANTED
      if (!granted) {
        notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
      }
    }
  }

  BoxWithConstraints(modifier = modifier.fillMaxSize()) {
    val isExpanded = maxWidth >= 600.dp

    Scaffold(
      containerColor = ObsidianBg,
      contentWindowInsets = WindowInsets.safeDrawing,
      snackbarHost = { SnackbarHost(snackbarHostState) },
      topBar = {
        TopAppBar(
          title = {
            Column {
              Text("APEX SKI", style = MaterialTheme.typography.titleLarge)
              Text(
                text = if (recorderState.isRecording) {
                  "REC ${formatDuration(recorderState.durationMs)} • ${recorderState.phoneSamplesWritten + recorderState.airPodSamplesWritten} samples"
                } else {
                  "Versione ${com.example.BuildConfig.VERSION_NAME}"
                },
                style = MaterialTheme.typography.labelSmall,
                color = if (recorderState.isRecording) AlpineMint else MistGray
              )
            }
          },
          colors = TopAppBarDefaults.topAppBarColors(
            containerColor = ObsidianSurface,
            titleContentColor = MaterialTheme.colorScheme.onSurface
          )
        )
      },
      bottomBar = {
        if (!isExpanded) {
          NavigationBar(
            containerColor = ObsidianSurface,
            windowInsets = WindowInsets.navigationBars
          ) {
            ApexDestination.entries.forEach { dest ->
              val selected = currentDestination == dest
              NavigationBarItem(
                selected = selected,
                onClick = { currentDestination = dest },
                icon = {
                  Icon(
                    imageVector = if (selected) dest.filledIcon else dest.outlinedIcon,
                    contentDescription = dest.label,
                    tint = if (selected) GlacierCyan else MistGray
                  )
                },
                label = { Text(dest.label, maxLines = 1) },
                modifier = Modifier.testTag("nav_${dest.route}")
              )
            }
          }
        }
      }
    ) { innerPadding ->
      Row(
        modifier = Modifier
          .fillMaxSize()
          .padding(innerPadding)
      ) {
        if (isExpanded) {
          NavigationRail(containerColor = ObsidianSurface) {
            ApexDestination.entries.forEach { dest ->
              val selected = currentDestination == dest
              NavigationRailItem(
                selected = selected,
                onClick = { currentDestination = dest },
                icon = {
                  Icon(
                    imageVector = if (selected) dest.filledIcon else dest.outlinedIcon,
                    contentDescription = dest.label
                  )
                },
                label = { Text(dest.label) },
                modifier = Modifier.testTag("rail_${dest.route}")
              )
            }
          }
        }

        when (currentDestination) {
          ApexDestination.RECORD -> RecorderScreen(viewModel, Modifier.weight(1f))
          ApexDestination.MONITOR -> MonitorAndTelemetryScreen(viewModel, Modifier.weight(1f))
          ApexDestination.CALIBRATE -> CalibrationScreen(viewModel, Modifier.weight(1f))
          ApexDestination.SESSIONS -> SessionsScreen(viewModel, Modifier.weight(1f))
          ApexDestination.DEVICES -> DeviceAndDiagnosticsScreen(
            viewModel = viewModel,
            hasBluetoothPermission = hasBluetoothPerm,
            onRequestBluetoothPermission = { btPermissionLauncher.launch(bluetoothPerms) },
            modifier = Modifier.weight(1f)
          )
        }
      }
    }
  }
}
