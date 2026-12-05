package com.example.diagnostics

import android.os.Process
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import com.example.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/** An append-only journal read through USB by the diagnostic variant. */
internal object UsbDiagnostics {
  private const val TAG = "SkipodsUsb"
  private const val FLUSH_MS = 250L
  private const val STORAGE_CHECK_MS = 5_000L
  private const val RECORDING_STORAGE_RESERVE = 512L * 1024 * 1024

  private data class Event(
    val type: String,
    val monotonicNs: Long,
    val utcMs: Long,
    val details: Map<String, Any?>
  )

  @Volatile private var queue: Channel<Event>? = null
  private val dropped = AtomicLong()

  fun start(filesDir: File, scope: CoroutineScope) {
    if (!BuildConfig.USB_DIAGNOSTICS || queue != null) return
    val input = Channel<Event>(16_384)
    queue = input
    val captureId = UUID.randomUUID().toString()
    scope.launch(Dispatchers.IO) {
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
            writer.write(line.toString())
            writer.newLine()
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
            if (available != null) write(available)
            val now = SystemClock.elapsedRealtime()
            if (now >= nextFlushMs) {
              val lost = dropped.getAndSet(0)
              if (lost != 0L) write(event("journal_drop", mapOf("count" to lost)))
              writer.flush()
              nextFlushMs = now + FLUSH_MS
            }
            if (now >= nextStorageCheckMs) {
              val freeBytes = filesDir.usableSpace
              if (freeBytes in 1 until RECORDING_STORAGE_RESERVE) {
                write(event("journal_stopped_low_storage", mapOf("available_bytes" to freeBytes)))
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
        queue = null
        input.cancel()
      }
    }
  }

  inline fun record(type: String, details: () -> Map<String, Any?> = { emptyMap() }) {
    if (BuildConfig.USB_DIAGNOSTICS) enqueue(type, details())
  }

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
