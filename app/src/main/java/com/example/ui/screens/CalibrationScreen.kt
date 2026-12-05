package com.example.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.calibration.CalibrationPhase
import com.example.calibration.CalibrationProfile
import com.example.calibration.CalibrationQuality
import com.example.calibration.CalibrationTarget
import com.example.ui.ApexSkiViewModel
import com.example.ui.theme.AlpineMint
import com.example.ui.theme.BlockerCoral
import com.example.ui.theme.GlacierCyan
import com.example.ui.theme.MistGray
import com.example.ui.theme.MonoMetricStyle
import com.example.ui.theme.SignalAmber
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CalibrationScreen(
  viewModel: ApexSkiViewModel,
  modifier: Modifier = Modifier
) {
  val target by viewModel.calibrationTarget.collectAsStateWithLifecycle()
  val location by viewModel.calMountingLocation.collectAsStateWithLifecycle()
  val orientation by viewModel.calPhoneOrientation.collectAsStateWithLifecycle()
  val notes by viewModel.calNotes.collectAsStateWithLifecycle()

  val phase by viewModel.calibrationEngine.phase.collectAsStateWithLifecycle()
  val progress by viewModel.calibrationEngine.progress.collectAsStateWithLifecycle()
  val torsoProfile by viewModel.calibrationEngine.torsoProfile.collectAsStateWithLifecycle()
  val leftProfile by viewModel.calibrationEngine.leftProfile.collectAsStateWithLifecycle()
  val rightProfile by viewModel.calibrationEngine.rightProfile.collectAsStateWithLifecycle()

  LazyColumn(
    modifier = modifier.fillMaxSize(),
    contentPadding = PaddingValues(16.dp),
    verticalArrangement = Arrangement.spacedBy(14.dp),
    horizontalAlignment = Alignment.CenterHorizontally
  ) {
    item {
      Column(modifier = Modifier.widthIn(max = 680.dp)) {
        InstrumentCard {
          Text("Right-Handed Coordinate Convention", style = MaterialTheme.typography.titleMedium)
          Text(
            "X: Forward (ski tip)  •  Y: Left  •  Z: Upward. Calibration profiles transform derived quantities only — raw IMU samples remain unmodified.",
            style = MaterialTheme.typography.bodyMedium,
            color = MistGray
          )
          FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CalibrationTarget.entries.forEach { t ->
              FilterChip(
                selected = target == t,
                onClick = { viewModel.setCalibrationTarget(t) },
                label = { Text(t.label) },
                modifier = Modifier.testTag("cal_target_${t.name.lowercase(Locale.US)}")
              )
            }
          }

          OutlinedTextField(
            value = location,
            onValueChange = { viewModel.updateCalibrationFields(it, orientation, notes) },
            label = { Text("Mounting Location") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true
          )
          OutlinedTextField(
            value = orientation,
            onValueChange = { viewModel.updateCalibrationFields(location, it, notes) },
            label = { Text("Device Orientation") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true
          )
          OutlinedTextField(
            value = notes,
            onValueChange = { viewModel.updateCalibrationFields(location, orientation, it) },
            label = { Text("Mounting Notes (e.g., strap tension, boot cuff angle)") },
            modifier = Modifier.fillMaxWidth()
          )
        }
      }
    }

    item {
      Column(modifier = Modifier.widthIn(max = 680.dp)) {
        InstrumentCard(
          borderColor = if (phase != CalibrationPhase.IDLE && phase != CalibrationPhase.COMPLETED) {
            GlacierCyan
          } else {
            MaterialTheme.colorScheme.outline
          }
        ) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
          ) {
            Text(phase.title, style = MaterialTheme.typography.titleMedium)
            StatusPill(
              text = target.label,
              color = GlacierCyan
            )
          }
          Text(phase.instruction, style = MaterialTheme.typography.bodyMedium, color = MistGray)

          LinearProgressIndicator(
            progress = { progress },
            modifier = Modifier.fillMaxWidth().height(6.dp),
            color = AlpineMint
          )

          Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (phase == CalibrationPhase.IDLE || phase == CalibrationPhase.COMPLETED) {
              Button(
                onClick = { viewModel.startCalibrationWizard() },
                modifier = Modifier.testTag("start_calibration_button")
              ) { Text("Start Calibration Wizard") }
            } else {
              Button(
                onClick = { viewModel.advanceCalibrationWizard() },
                modifier = Modifier.testTag("advance_calibration_button")
              ) {
                Text(
                  if (phase == CalibrationPhase.GUIDED_ROLL_ROTATION) "Compute & Save Profile"
                  else "Next Calibration Step"
                )
              }
              OutlinedButton(
                onClick = { viewModel.calibrationEngine.resetWizard() },
                modifier = Modifier.testTag("cancel_calibration_button")
              ) { Text("Cancel") }
            }
          }
        }
      }
    }

    item {
      Column(modifier = Modifier.widthIn(max = 680.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SavedProfileCard("Torso Calibration Profile", torsoProfile)
        SavedProfileCard("Left Boot Calibration Profile", leftProfile)
        SavedProfileCard("Right Boot Calibration Profile", rightProfile)
      }
    }
  }
}

@Composable
private fun SavedProfileCard(title: String, profile: CalibrationProfile?) {
  InstrumentCard {
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically
    ) {
      Text(title, style = MaterialTheme.typography.titleMedium)
      val qColor = when (profile?.calibrationQuality) {
        CalibrationQuality.GOOD -> AlpineMint
        CalibrationQuality.FAIR -> SignalAmber
        CalibrationQuality.POOR -> BlockerCoral
        else -> MistGray
      }
      StatusPill(profile?.calibrationQuality?.name ?: "NOT_CALIBRATED", qColor)
    }

    if (profile == null) {
      Text("No saved profile for this mount yet.", style = MaterialTheme.typography.bodyMedium, color = MistGray)
    } else {
      Text("Mount: ${profile.mountingLocation} (${profile.phoneOrientation})", style = MaterialTheme.typography.bodyMedium)
      Text(
        text = String.format(
          Locale.US,
          "Quat [w,x,y,z]: [%.3f, %.3f, %.3f, %.3f]",
          profile.quaternionWxyz[0], profile.quaternionWxyz[1], profile.quaternionWxyz[2], profile.quaternionWxyz[3]
        ),
        style = MonoMetricStyle,
        color = GlacierCyan
      )
      Text(
        text = String.format(
          Locale.US,
          "Gyro bias: [%.4f, %.4f, %.4f] | StdDev: %.4f",
          profile.gyroBias[0], profile.gyroBias[1], profile.gyroBias[2], profile.stationaryStdDev
        ),
        style = MonoMetricStyle,
        color = MistGray
      )
    }
  }
}
