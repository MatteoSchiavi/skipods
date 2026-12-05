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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Archive
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.Watch
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.recording.SessionSummary
import com.example.ui.ApexSkiViewModel
import com.example.ui.theme.AlpineMint
import com.example.ui.theme.BlockerCoral
import com.example.ui.theme.GlacierCyan
import com.example.ui.theme.MistGray
import com.example.ui.theme.SignalAmber
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SessionsScreen(
  viewModel: ApexSkiViewModel,
  modifier: Modifier = Modifier
) {
  val sessions by viewModel.sessions.collectAsStateWithLifecycle()
  val recovered by viewModel.recoveredSessionIds.collectAsStateWithLifecycle()

  var editingGarminFor by remember { mutableStateOf<SessionSummary?>(null) }
  var garminInput by remember { mutableStateOf("") }
  var goproInput by remember { mutableStateOf("") }

  LazyColumn(
    modifier = modifier.fillMaxSize(),
    contentPadding = PaddingValues(16.dp),
    verticalArrangement = Arrangement.spacedBy(12.dp),
    horizontalAlignment = Alignment.CenterHorizontally
  ) {
    if (recovered.isNotEmpty()) {
      item {
        Column(modifier = Modifier.widthIn(max = 680.dp)) {
          InstrumentCard(borderColor = SignalAmber) {
            Text("Crash-Recovered Sessions", style = MaterialTheme.typography.titleMedium, color = SignalAmber)
            Text(
              "Recovered ${recovered.size} interrupted session(s) cleanly: ${recovered.joinToString(", ")}",
              style = MaterialTheme.typography.bodyMedium
            )
          }
        }
      }
    }

    if (sessions.isEmpty()) {
      item {
        Column(modifier = Modifier.widthIn(max = 680.dp)) {
          InstrumentCard {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
              Icon(Icons.Outlined.FolderOpen, contentDescription = null, tint = GlacierCyan)
              Text("No Recorded Sessions Yet", style = MaterialTheme.typography.titleMedium)
            }
            Text(
              "Start an acquisition on the Record tab. Datasets are recorded to versioned binary files and exported post-recording to CSV + SHA-256 manifest + ZIP.",
              style = MaterialTheme.typography.bodyMedium,
              color = MistGray
            )
          }
        }
      }
    }

    items(sessions, key = { it.sessionId }) { session ->
      Column(modifier = Modifier.widthIn(max = 680.dp)) {
        SessionCard(
          session = session,
          onAttachGarmin = {
            editingGarminFor = session
            garminInput = session.garminActivityReference
            goproInput = ""
          },
          onExport = { viewModel.exportSession(session.sessionId) },
          onExportBinary = { viewModel.exportSession(session.sessionId, includeCsv = false) },
          onShare = { viewModel.shareSessionZip(session.sessionId) },
          onDelete = { viewModel.deleteSession(session.sessionId) }
        )
      }
    }
  }

  editingGarminFor?.let { target ->
    AlertDialog(
      onDismissRequest = { editingGarminFor = null },
      title = { Text("Attach Garmin FIT / GoPro Reference") },
      text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
          Text(
            "Link offline Garmin Fenix 7 Pro FIT activity ID or filename for UTC post-processing alignment (~1s FIT resolution).",
            style = MaterialTheme.typography.bodyMedium,
            color = MistGray
          )
          OutlinedTextField(
            value = garminInput,
            onValueChange = { garminInput = it },
            label = { Text("Garmin Activity ID / FIT file") },
            placeholder = { Text("e.g., 14589201234.fit") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
          )
          OutlinedTextField(
            value = goproInput,
            onValueChange = { goproInput = it },
            label = { Text("GoPro Hero 10 Clip Reference (optional)") },
            placeholder = { Text("e.g., GX010042.MP4") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
          )
        }
      },
      confirmButton = {
        Button(onClick = {
          viewModel.attachGarminReference(target.sessionId, garminInput, goproInput)
          editingGarminFor = null
        }) { Text("Save Reference") }
      },
      dismissButton = {
        TextButton(onClick = { editingGarminFor = null }) { Text("Cancel") }
      }
    )
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SessionCard(
  session: SessionSummary,
  onAttachGarmin: () -> Unit,
  onExport: () -> Unit,
  onExportBinary: () -> Unit,
  onShare: () -> Unit,
  onDelete: () -> Unit
) {
  val dateStr = remember(session.startUtcMs) {
    SimpleDateFormat("yyyy-MM-dd HH:mm:ss 'UTC'", Locale.US).format(Date(session.startUtcMs))
  }
  InstrumentCard {
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically
    ) {
      Column(modifier = Modifier.weight(1f)) {
        Text(session.sessionName, style = MaterialTheme.typography.titleMedium)
        Text("${session.sessionId} • $dateStr", style = MaterialTheme.typography.labelSmall, color = MistGray)
      }
      if (session.recoveredFromCrash) {
        StatusPill("RECOVERED", SignalAmber)
      } else if (session.hasZipExport) {
        StatusPill("ZIP READY", AlpineMint)
      }
    }

    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
      MetricCell("Duration", formatDuration(session.durationMs), Modifier.weight(1f))
      MetricCell("Torso Samples", "${session.phoneSampleCount}", Modifier.weight(1f), GlacierCyan)
      MetricCell("AirPods Samples", "${session.airPodSampleCount}", Modifier.weight(1f))
      MetricCell("Size", "${session.sizeBytes / 1024} KB", Modifier.weight(1f))
    }

    if (session.garminActivityReference.isNotBlank()) {
      Text(
        "Garmin FIT Ref: ${session.garminActivityReference}",
        style = MaterialTheme.typography.labelSmall,
        color = AlpineMint
      )
    }

    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
      Button(
        onClick = onExport,
        modifier = Modifier.testTag("export_session_${session.sessionId}")
      ) {
        Icon(Icons.Outlined.Archive, contentDescription = null, modifier = Modifier.size(16.dp))
        Spacer(Modifier.size(6.dp))
        Text("Export CSV+ZIP")
      }
      OutlinedButton(
        onClick = onExportBinary
      ) { Text("ZIP binario") }
      OutlinedButton(
        onClick = onShare,
        modifier = Modifier.testTag("share_session_${session.sessionId}")
      ) {
        Icon(Icons.Outlined.Share, contentDescription = null, modifier = Modifier.size(16.dp))
        Spacer(Modifier.size(6.dp))
        Text("Share")
      }
      OutlinedButton(onClick = onAttachGarmin) {
        Icon(Icons.Outlined.Watch, contentDescription = null, modifier = Modifier.size(16.dp))
        Spacer(Modifier.size(6.dp))
        Text("Garmin Ref")
      }
      OutlinedButton(onClick = onDelete) {
        Icon(Icons.Outlined.Delete, contentDescription = null, tint = BlockerCoral, modifier = Modifier.size(16.dp))
        Spacer(Modifier.size(4.dp))
        Text("Delete", color = BlockerCoral)
      }
    }
  }
}
