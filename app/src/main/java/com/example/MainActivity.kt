package com.example

import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import com.example.ui.ApexSkiViewModel
import com.example.diagnostics.UsbDiagnostics
import com.example.ui.screens.MainAppShell
import com.example.ui.theme.MyApplicationTheme

class MainActivity : ComponentActivity() {

  private val viewModel: ApexSkiViewModel by viewModels()

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge(
      statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
      navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
    )
    setContent {
      MyApplicationTheme {
        MainAppShell(viewModel = viewModel)
      }
    }
  }

  override fun onStart() {
    super.onStart()
    UsbDiagnostics.record("activity_started")
    (application as ApexSkiApplication).isScreenInteractive.value = true
  }

  override fun onStop() {
    super.onStop()
    UsbDiagnostics.record("activity_stopped")
    (application as ApexSkiApplication).isScreenInteractive.value = false
  }
}
