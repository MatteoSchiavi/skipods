package com.example.storage

import android.content.Context
import com.example.recording.SessionMetadata
import com.example.recording.SessionSummary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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

  suspend fun scanAndRecoverInterruptedSessions() = withContext(Dispatchers.IO) {
    val recovered = mutableListOf<String>()
    val dirs = sessionsRoot.listFiles()?.filter { it.isDirectory }.orEmpty()
    for (dir in dirs) {
      val lock = File(dir, "active_session.lock")
      if (lock.exists()) {
        // Recover interrupted session cleanly by updating metadata flag and closing lock
        val metaFile = File(dir, "metadata.json")
        if (metaFile.exists()) {
          val parsed = JsonSerializer.sessionMetadataFromJson(metaFile.readText())
          if (parsed != null) {
            val fixed = parsed.copy(
              endUtcMs = parsed.endUtcMs ?: System.currentTimeMillis(),
              recoveredFromUncleanExit = true
            )
            metaFile.writeText(JsonSerializer.sessionMetadataToJson(fixed))
          }
        }
        lock.delete()
        recovered += dir.name
      }
    }
    _recoveredSessionIds.value = recovered
    refreshSessions()
  }

  suspend fun refreshSessions() = withContext(Dispatchers.IO) {
    val dirs = sessionsRoot.listFiles()?.filter { it.isDirectory }
      ?.sortedByDescending { it.lastModified() }
      .orEmpty()
    val list = dirs.mapNotNull { dir -> buildSummary(dir) }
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
    var completeness = 100f
    val qualityFile = File(dir, "quality_report.json")
    if (qualityFile.exists()) {
      runCatching {
        val q = JsonSerializer.parseObject(qualityFile.readText())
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
    val markerCount = if (eventsFile.exists()) eventsFile.readLines().count { it.isNotBlank() } else 0
    val totalSize = dir.listFiles()?.sumOf { it.length() } ?: 0L
    val zipFile = File(exportsRoot, "${dir.name}.zip")

    return SessionSummary(
      sessionId = sessionId,
      sessionName = meta?.sessionName ?: sessionId,
      startUtcMs = meta?.startUtcMs ?: dir.lastModified(),
      durationMs = durationMs,
      phoneSampleCount = phoneSamples,
      airPodSampleCount = airPodSamples,
      rawPacketCount = File(dir, "raw_packets.bin").let { if (it.exists()) it.length() else 0L },
      markerCount = markerCount,
      completenessPercent = completeness,
      sizeBytes = totalSize,
      hasZipExport = zipFile.exists(),
      zipFileName = if (zipFile.exists()) zipFile.name else null,
      garminActivityReference = meta?.garminActivityReference ?: "",
      recoveredFromCrash = meta?.recoveredFromUncleanExit ?: false
    )
  }

  suspend fun attachGarminReference(sessionId: String, garminRef: String, goproRef: String): Result<Unit> =
    withContext(Dispatchers.IO) {
      runCatching {
        val dir = File(sessionsRoot, sessionId)
        val metaFile = File(dir, "metadata.json")
        val existing = JsonSerializer.sessionMetadataFromJson(metaFile.readText())
          ?: error("Metadata missing for session $sessionId")
        val updated = existing.copy(
          garminActivityReference = garminRef.trim(),
          goproClipReference = goproRef.trim()
        )
        metaFile.writeText(JsonSerializer.sessionMetadataToJson(updated))
        exportManager.writeManifest(dir)
        refreshSessions()
      }
    }

  suspend fun exportSession(sessionId: String): Result<File> {
    val dir = File(sessionsRoot, sessionId)
    val res = exportManager.exportSessionToCsvAndZip(dir)
    refreshSessions()
    return res
  }

  suspend fun deleteSession(sessionId: String) = withContext(Dispatchers.IO) {
    File(sessionsRoot, sessionId).deleteRecursively()
    File(exportsRoot, "$sessionId.zip").delete()
    refreshSessions()
  }

  fun getExportedZipFile(sessionId: String): File = File(exportsRoot, "$sessionId.zip")
}
