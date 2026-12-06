package com.example.diagnostics

import android.os.Process
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import com.example.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.BufferedWriter
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/** The diagnostic variant keeps a USB journal and a sealed copy of each session's events. */
internal object UsbDiagnostics {
  private const val TAG = "SkipodsUsb"
  private const val FLUSH_MS = 250L
  private const val STORAGE_CHECK_MS = 5_000L
  private const val RECORDING_STORAGE_RESERVE = 512L * 1024 * 1024
  private const val SESSION_COMMAND_TIMEOUT_MS = 5_000L
  const val SESSION_FILE = "diagnostics.ndjson"
  const val SESSION_STATUS_FILE = "diagnostics_status.json"
  private const val PARTIAL_FILE = ".diagnostics.ndjson.partial"

  private sealed interface Entry
  private data class Event(
    val type: String,
    val monotonicNs: Long,
    val utcMs: Long,
    val details: Map<String, Any?>
  ) : Entry
  private data class Begin(val capture: SessionCapture) : Entry
  private data class End(val capture: SessionCapture, val interrupted: Boolean) : Entry

  internal class SessionCapture internal constructor(val dir: File) {
    val finished = CompletableDeferred<SessionResult>()
  }

  internal data class SessionResult(val status: String, val events: Long, val dropped: Long)

  private class SessionSink(val capture: SessionCapture, val writer: BufferedWriter) {
    var events = 0L
    var dropped = 0L
  }

  @Volatile private var queue: Channel<Entry>? = null
  private val dropped = AtomicLong()

  fun start(filesDir: File, scope: CoroutineScope) {
    if (queue != null) return
    val input = Channel<Entry>(16_384)
    queue = input
    val captureId = UUID.randomUUID().toString()
    scope.launch(Dispatchers.IO) {
      var session: SessionSink? = null
      fun closeSession(status: String) {
        val sink = session ?: return
        session = null
        val closed = runCatching { sink.writer.close() }.isSuccess
        sink.capture.finished.complete(SessionResult(if (closed) status else "io_error", sink.events, sink.dropped))
      }

      try {
        val journal = File(filesDir, "usb-diagnostics.ndjson")
        val previousCapture = journal.length() > 0L
        FileOutputStream(journal, true).writer(Charsets.UTF_8).buffered(64 * 1024).use { writer ->
          if (previousCapture) writer.newLine()
          var sequence = 0L
          fun write(event: Event) {
            val fields = JSONObject()
            for ((key, value) in event.details) fields.put(key, encode(value))
            val line = JSONObject()
              .put("capture_id", captureId)
              .put("sequence", ++sequence)
              .put("type", event.type)
              .put("monotonic_ns", event.monotonicNs)
              .put("utc_ms", event.utcMs)
              .put("data", fields)
            val serialized = line.toString()
            writer.write(serialized)
            writer.newLine()
            session?.let { sink ->
              try {
                sink.writer.write(serialized)
                sink.writer.newLine()
                sink.events++
                if (event.type == "journal_drop") sink.dropped += event.details["count"] as Long
              } catch (error: IOException) {
                Log.e(TAG, "Session diagnostic copy stopped", error)
                closeSession("io_error")
              }
            }
          }
          fun writeDrops() {
            val lost = dropped.getAndSet(0)
            if (lost != 0L) write(event("journal_drop", mapOf("count" to lost)))
          }
          write(event("journal_started", mapOf(
            "pid" to Process.myPid(), "version" to BuildConfig.VERSION_NAME,
            "package" to BuildConfig.APPLICATION_ID, "schema" to 1
          )))
          writer.flush()
          var nextFlushMs = SystemClock.elapsedRealtime() + FLUSH_MS
          var nextStorageCheckMs = SystemClock.elapsedRealtime()
          while (true) {
            val available = input.tryReceive().getOrNull()
                ?: withTimeoutOrNull(FLUSH_MS) { input.receive() }
            when (available) {
              is Event -> write(available)
              is Begin -> {
                writeDrops()
                closeSession("interrupted")
                val capture = available.capture
                try {
                  session = SessionSink(capture, File(capture.dir, PARTIAL_FILE).bufferedWriter(Charsets.UTF_8, 64 * 1024))
                  write(event("session_diagnostics_started", mapOf(
                    "session_id" to capture.dir.name, "version" to BuildConfig.VERSION_NAME, "schema" to 1
                  )))
                } catch (error: IOException) {
                  Log.e(TAG, "Cannot open session diagnostic copy", error)
                  capture.finished.complete(SessionResult("io_error", 0, 0))
                }
              }
              is End -> if (session?.capture === available.capture) {
                writeDrops()
                write(event("session_diagnostics_ended", mapOf(
                  "session_id" to available.capture.dir.name, "interrupted" to available.interrupted
                )))
                closeSession(if (available.interrupted) "interrupted" else "complete")
              }
              null -> Unit
            }
            val now = SystemClock.elapsedRealtime()
            if (now >= nextFlushMs) {
              writeDrops()
              writer.flush()
              try {
                session?.writer?.flush()
              } catch (error: IOException) {
                Log.e(TAG, "Cannot flush session diagnostic copy", error)
                closeSession("io_error")
              }
              nextFlushMs = now + FLUSH_MS
            }
            if (now >= nextStorageCheckMs) {
              val freeBytes = filesDir.usableSpace
              if (freeBytes in 1 until RECORDING_STORAGE_RESERVE) {
                writeDrops()
                write(event("journal_stopped_low_storage", mapOf("available_bytes" to freeBytes)))
                closeSession("low_storage")
                Log.w(TAG, "USB diagnostic journal stopped to reserve space for recording")
                break
              }
              nextStorageCheckMs = now + STORAGE_CHECK_MS
            }
          }
        }
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (error: Exception) {
        Log.e(TAG, "USB diagnostic journal stopped", error)
      } finally {
        closeSession("io_error")
        queue = null
        input.cancel()
      }
    }
  }

  suspend fun beginSession(dir: File): SessionCapture? {
    val input = queue ?: return null
    val capture = SessionCapture(dir)
    return withTimeoutOrNull(SESSION_COMMAND_TIMEOUT_MS) {
      if (runCatching { input.send(Begin(capture)) }.isSuccess) capture else null
    }
  }

  suspend fun finishSession(dir: File, capture: SessionCapture?, interrupted: Boolean = false) {
    if (!BuildConfig.USB_DIAGNOSTICS && capture == null) return
    val result = if (capture == null) {
      SessionResult("unavailable", 0, 0)
    } else {
      withTimeoutOrNull(SESSION_COMMAND_TIMEOUT_MS) {
        if (!capture.finished.isCompleted) {
          val input = queue ?: return@withTimeoutOrNull SessionResult("unavailable", 0, 0)
          runCatching { input.send(End(capture, interrupted)) }
        }
        capture.finished.await()
      } ?: SessionResult("timeout", 0, 0)
    }
    val partial = File(dir, PARTIAL_FILE)
    val closed = capture?.finished?.isCompleted == true
    val sealed = closed && partial.isFile && partial.renameTo(File(dir, SESSION_FILE))
    val status = when {
      sealed && result.status == "complete" && result.dropped > 0L -> "complete_with_drops"
      sealed || result.status != "complete" -> result.status
      else -> "io_error"
    }
    writeSessionStatus(dir, status, result.events, result.dropped, sealed)
  }

  /** Called on startup while recovering a session left by a previous process. */
  fun recoverSession(dir: File) {
    val partial = File(dir, PARTIAL_FILE)
    if (!partial.isFile || !partial.renameTo(File(dir, SESSION_FILE))) return
    writeSessionStatus(dir, "interrupted", null, null, true)
  }

  private fun writeSessionStatus(dir: File, status: String, events: Long?, lost: Long?, hasFile: Boolean) {
    val report = JSONObject()
      .put("status", status)
      .put("file", if (hasFile) SESSION_FILE else JSONObject.NULL)
      .put("events", events ?: JSONObject.NULL)
      .put("dropped_events", lost ?: JSONObject.NULL)
    runCatching { File(dir, SESSION_STATUS_FILE).writeText(report.toString()) }
      .onFailure { Log.e(TAG, "Cannot write session diagnostic status", it) }
  }

  inline fun record(type: String, details: () -> Map<String, Any?> = { emptyMap() }) {
    if (isRunning()) enqueue(type, details())
  }

  fun isRunning(): Boolean = queue != null

  fun enqueue(type: String, details: Map<String, Any?>) {
    val input = queue ?: return
    val result = input.trySend(event(type, details))
    if (!result.isSuccess && !result.isClosed) dropped.incrementAndGet()
  }

  private fun event(type: String, details: Map<String, Any?>) =
    Event(type, SystemClock.elapsedRealtimeNanos(), System.currentTimeMillis(), details)

  private fun encode(value: Any?): Any = when (value) {
    null -> JSONObject.NULL
    is ByteArray -> Base64.encodeToString(value, Base64.NO_WRAP)
    is Double -> if (value.isFinite()) value else JSONObject.NULL
    is Float -> if (value.isFinite()) value.toDouble() else JSONObject.NULL
    else -> value
  }
}
