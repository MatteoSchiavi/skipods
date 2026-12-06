package com.example.storage

import android.content.Context
import com.example.diagnostics.UsbDiagnostics
import com.example.recording.SessionMetadata
import com.example.recording.SessionSummary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

class SessionRepository(
  private val filesDir: File,
  private val exportManager: ExportManager
) {
  constructor(context: Context, exportManager: ExportManager) : this(context.filesDir, exportManager)

  val sessionsRoot: File
    get() = File(filesDir, "sessions").apply { mkdirs() }

  val exportsRoot: File
    get() = File(filesDir, "exports").apply { mkdirs() }

  private val _sessions = MutableStateFlow<List<SessionSummary>>(emptyList())
  val sessions: StateFlow<List<SessionSummary>> = _sessions.asStateFlow()

  private val _recoveredSessionIds = MutableStateFlow<List<String>>(emptyList())
  val recoveredSessionIds: StateFlow<List<String>> = _recoveredSessionIds.asStateFlow()
  private val maintenance = Mutex()
  private var startupRecoveryDone = false

  suspend fun scanAndRecoverInterruptedSessions() = withContext(Dispatchers.IO) {
    maintenance.withLock {
      if (startupRecoveryDone) return@withLock
      val recovered = mutableListOf<String>()
      for (dir in sessionsRoot.listFiles().orEmpty().filter { it.isDirectory }) {
        if (File(dir, "active_session.lock").exists()) {
          if (runCatching {
              UsbDiagnostics.recoverSession(dir)
              markInterrupted(dir)
            }.isSuccess) recovered += dir.name
        }
      }
      _recoveredSessionIds.value = recovered
      startupRecoveryDone = true
      refreshSessions()
    }
  }

  internal fun markInterrupted(dir: File) {
    val metadataFile = File(dir, "metadata.json")
    val metadata = runCatching { JsonSerializer.sessionMetadataFromJson(metadataFile.readText()) }.getOrNull()
    val checkpoint = runCatching {
      JsonSerializer.parseObject(File(dir, "writer_checkpoint.json").readText())
    }.getOrNull()
    val checkpointMono = (checkpoint?.get("monotonic_ns") as? Number)?.toLong()
    val checkpointUtc = (checkpoint?.get("utc_ms") as? Number)?.toLong()
    if (metadata != null) {
      val usableCheckpoint = checkpointMono != null && checkpointMono >= metadata.startMonotonicNs
      metadataFile.writeSessionText(JsonSerializer.sessionMetadataToJson(metadata.copy(
        endUtcMs = metadata.endUtcMs ?: checkpointUtc.takeIf { usableCheckpoint },
        endMonotonicNs = metadata.endMonotonicNs ?: checkpointMono.takeIf { usableCheckpoint },
        recoveredFromUncleanExit = true
      )))
    } else {
      File(dir, "interrupted_session.json").writeSessionText("{\"recovered_from_unclean_exit\":true}")
    }
    File(dir, "manifest.json").delete()
    val lock = File(dir, "active_session.lock")
    check(!lock.exists() || lock.delete()) { "Impossibile chiudere la sessione interrotta" }
  }

  suspend fun refreshSessions() = withContext(Dispatchers.IO) {
    val dirs = sessionsRoot.listFiles()?.filter { it.isDirectory && !File(it, "active_session.lock").exists() }
      ?.sortedByDescending { it.lastModified() }
      .orEmpty()
    val list = dirs.mapNotNull { dir -> runCatching { buildSummary(dir) }.getOrNull() }
    _sessions.value = list
  }

  private fun buildSummary(dir: File): SessionSummary? {
    val metaFile = File(dir, "metadata.json")
    val meta = if (metaFile.exists()) JsonSerializer.sessionMetadataFromJson(metaFile.readText()) else null
    val sessionId = meta?.sessionId ?: dir.name
    val durationMs = if (meta?.endMonotonicNs != null) {
      ((meta.endMonotonicNs - meta.startMonotonicNs) / 1_000_000L).coerceAtLeast(0L)
    } else 0L

    var phoneSamples = 0L
    var airPodSamples = 0L
    var rawPackets = 0L
    var completeness = 100f
    val qualityFile = File(dir, "quality_report.json")
    if (qualityFile.exists()) {
      runCatching {
        val q = JsonSerializer.parseObject(qualityFile.readText())
        rawPackets = (q?.get("raw_packets_written") as? Number)?.toLong() ?: 0L
        @Suppress("UNCHECKED_CAST")
        val arr = q?.get("streams") as? List<Map<String, Any?>>
        var totalGot = 0L
        var totalExpected = 0L
        if (arr != null) {
          for (item in arr) {
            val name = (item["stream_name"] as? String) ?: ""
            val cnt = (item["sample_count"] as? Number)?.toLong() ?: 0L
            val miss = (item["missing_estimate"] as? Number)?.toLong() ?: 0L
            if (name.startsWith("imu_")) airPodSamples += cnt else phoneSamples += cnt
            totalGot += cnt
            totalExpected += (cnt + miss)
          }
        }
        if (totalExpected > 0L) {
          completeness = (totalGot * 100f / totalExpected).coerceIn(0f, 100f)
        }
      }
    }

    val eventsFile = File(dir, "events.jsonl")
    val markerCount = if (eventsFile.exists()) eventsFile.useLines { lines -> lines.count { it.isNotBlank() } } else 0
    val totalSize = dir.listFiles()?.sumOf { it.length() } ?: 0L
    val zipFile = getExportedZipFile(dir.name)

    return SessionSummary(
      sessionId = sessionId,
      sessionName = meta?.sessionName ?: sessionId,
      startUtcMs = meta?.startUtcMs ?: dir.lastModified(),
      durationMs = durationMs,
      phoneSampleCount = phoneSamples,
      airPodSampleCount = airPodSamples,
      rawPacketCount = rawPackets,
      markerCount = markerCount,
      completenessPercent = completeness,
      sizeBytes = totalSize,
      hasZipExport = zipFile.exists(),
      zipFileName = if (zipFile.exists()) zipFile.name else null,
      garminActivityReference = meta?.garminActivityReference ?: "",
      recoveredFromCrash = meta?.recoveredFromUncleanExit ?: File(dir, "interrupted_session.json").exists()
    )
  }

  suspend fun attachGarminReference(sessionId: String, garminRef: String, goproRef: String): Result<Unit> =
    withContext(Dispatchers.IO) {
      maintenance.withLock { runCatching {
        val dir = File(sessionsRoot, sessionId)
        check(!File(dir, "active_session.lock").exists()) { "La sessione è ancora in scrittura" }
        val metaFile = File(dir, "metadata.json")
        val existing = JsonSerializer.sessionMetadataFromJson(metaFile.readText())
          ?: error("Metadata missing for session $sessionId")
        val updated = existing.copy(
          garminActivityReference = garminRef.trim(),
          goproClipReference = goproRef.trim()
        )
        metaFile.writeSessionText(JsonSerializer.sessionMetadataToJson(updated))
        File(exportsRoot, "$sessionId.zip").delete()
        File(exportsRoot, "$sessionId-binary.zip").delete()
        exportManager.writeManifest(dir)
        refreshSessions()
      } }
    }

  suspend fun exportSession(sessionId: String, includeCsv: Boolean = true): Result<File> = maintenance.withLock {
    exportManager.exportSessionToCsvAndZip(File(sessionsRoot, sessionId), includeCsv).also { refreshSessions() }
  }

  suspend fun deleteSession(sessionId: String) = withContext(Dispatchers.IO) {
    maintenance.withLock {
      val dir = File(sessionsRoot, sessionId)
      check(!File(dir, "active_session.lock").exists()) { "La sessione è ancora in scrittura" }
      dir.deleteRecursively()
      File(exportsRoot, "$sessionId.zip").delete()
      File(exportsRoot, "$sessionId-binary.zip").delete()
      refreshSessions()
    }
  }

  fun getExportedZipFile(sessionId: String): File {
    val full = File(exportsRoot, "$sessionId.zip")
    val binary = File(exportsRoot, "$sessionId-binary.zip")
    return if (binary.lastModified() > full.lastModified()) binary else full
  }
}
