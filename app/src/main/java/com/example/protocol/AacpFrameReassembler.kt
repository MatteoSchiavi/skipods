package com.example.protocol

/**
 * Bounded stream reassembler for AACP frames received over Classic L2CAP PSM 0x1001.
 * Handles fragmented length-delimited opcode 0x0017 frames (16-bit LE body length at offset 10)
 * as well as concatenated frames arriving within a single socket read, while retaining
 * provenance back to the original socket read chunk packet indices.
 */
class AacpFrameReassembler(
  private val maxBufferBytes: Int = 65_536,
  private val maxBodyLength: Int = 16_384
) {

  data class ReassembledFrame(
    val bytes: ByteArray,
    val monotonicNs: Long,
    val firstPacketIndex: Long,
    val lastPacketIndex: Long,
    val wasFragmented: Boolean,
    val wasCoalesced: Boolean
  ) {
    override fun equals(other: Any?): Boolean {
      if (this === other) return true
      if (other !is ReassembledFrame) return false
      return firstPacketIndex == other.firstPacketIndex &&
        lastPacketIndex == other.lastPacketIndex &&
        bytes.contentEquals(other.bytes)
    }

    override fun hashCode(): Int = 31 * lastPacketIndex.hashCode() + bytes.contentHashCode()
  }

  data class ResyncAnomaly(
    val reason: String,
    val droppedBytes: Int,
    val packetIndex: Long
  )

  data class ReassemblyResult(
    val frames: List<ReassembledFrame>,
    val anomalies: List<ResyncAnomaly>,
    val pendingBufferedBytes: Int
  )

  private data class ChunkSpan(
    var startOffset: Int,
    var endOffset: Int,
    val packetIndex: Long,
    val monotonicNs: Long
  )

  private var buffer = ByteArray(8192)
  private var size = 0
  private val spans = ArrayDeque<ChunkSpan>()

  @Synchronized
  fun reset() {
    size = 0
    spans.clear()
  }

  @Synchronized
  fun pendingBytes(): Int = size

  @Synchronized
  fun pendingPacketIndices(): Set<Long> = spans.mapTo(linkedSetOf()) { it.packetIndex }

  @Synchronized
  fun ingestChunk(chunk: ByteArray, monotonicNs: Long, packetIndex: Long): ReassemblyResult {
    if (chunk.isEmpty()) {
      return ReassemblyResult(emptyList(), emptyList(), size)
    }

    val anomalies = mutableListOf<ResyncAnomaly>()

    if (chunk.size > maxBufferBytes) {
      size = 0
      spans.clear()
      anomalies += ResyncAnomaly("Chunk exceeded maxBufferBytes (${chunk.size} > $maxBufferBytes)", chunk.size, packetIndex)
      return ReassemblyResult(emptyList(), anomalies, 0)
    }

    if (size + chunk.size > maxBufferBytes) {
      val dropped = size
      size = 0
      spans.clear()
      anomalies += ResyncAnomaly("Buffer overflow reset before append ($dropped B dropped)", dropped, packetIndex)
    }

    ensureCapacity(size + chunk.size)
    val startOff = size
    System.arraycopy(chunk, 0, buffer, startOff, chunk.size)
    size += chunk.size
    spans.addLast(ChunkSpan(startOff, size, packetIndex, monotonicNs))

    val extracted = mutableListOf<Pair<Int, Int>>() // [start, end)
    var cursor = 0

    while (cursor < size) {
      val avail = size - cursor
      if (avail < 4) {
        // Keep trailing 1..3 bytes in case header splits across read boundary
        break
      }

      if (matchesBytes(cursor, HANDSHAKE_ACK_PREFIX)) {
        val nextAacp = findNextHeader(cursor + 4)
        val end = if (nextAacp >= 0) nextAacp else size
        extracted += cursor to end
        cursor = end
        continue
      }

      if (matchesBytes(cursor, AACP_COMMON_PREFIX)) {
        if (avail < 6) {
          // Need opcode bytes 4..5
          break
        }
        val opLow = buffer[cursor + 4].toInt() and 0xFF
        val opHigh = buffer[cursor + 5].toInt() and 0xFF
        val isRemoteHid = (opLow == 0x17 && opHigh == 0x00)

        if (isRemoteHid) {
          if (avail < 12) {
            // Wait for 12-byte AACP header with bodyLength at offset 10..11
            break
          }
          val bodyLen = (buffer[cursor + 10].toInt() and 0xFF) or
            ((buffer[cursor + 11].toInt() and 0xFF) shl 8)
          if (bodyLen < 4 || bodyLen > maxBodyLength) {
            anomalies += ResyncAnomaly(
              "Invalid 0x17 bodyLength=$bodyLen at offset=$cursor; resyncing",
              4,
              packetIndexForOffset(cursor, packetIndex)
            )
            cursor += 4
            continue
          }
          val totalFrameLen = 12 + bodyLen
          if (avail < totalFrameLen) {
            // Fragmented 0x17 frame: wait for remainder
            break
          }
          extracted += cursor to (cursor + totalFrameLen)
          cursor += totalFrameLen
        } else {
          // Non-0x17 AACP control frame (battery, primary earbud switch, ear detection, handshake, etc.)
          val nextAacp = findNextHeader(cursor + 6)
          val end = if (nextAacp >= 0) nextAacp else size
          extracted += cursor to end
          cursor = end
        }
        continue
      }

      // Out-of-sync prefix: scan forward for next 04 00 04 00 or 01 00 04 00
      val nextSync = findNextHeader(cursor + 1)
      if (nextSync >= 0) {
        val dropLen = nextSync - cursor
        anomalies += ResyncAnomaly(
          "Resync skipped $dropLen non-AACP prefix bytes",
          dropLen,
          packetIndexForOffset(cursor, packetIndex)
        )
        cursor = nextSync
      } else {
        // Keep last 3 bytes in case header starts near end of chunk
        val safeDrop = (size - 3).coerceAtLeast(cursor) - cursor
        if (safeDrop > 0) {
          anomalies += ResyncAnomaly(
            "Resync discarded $safeDrop unmatched bytes",
            safeDrop,
            packetIndexForOffset(cursor, packetIndex)
          )
          cursor += safeDrop
        }
        break
      }
    }

    val coalesced = extracted.size > 1
    val frames = extracted.map { (start, end) ->
      var firstPkt = Long.MAX_VALUE
      var lastPkt = Long.MIN_VALUE
      var latestMono = monotonicNs
      var spanCount = 0
      for (sp in spans) {
        if (sp.endOffset > start && sp.startOffset < end) {
          spanCount++
          if (sp.packetIndex < firstPkt) firstPkt = sp.packetIndex
          if (sp.packetIndex > lastPkt) {
            lastPkt = sp.packetIndex
            latestMono = sp.monotonicNs
          }
        }
      }
      if (firstPkt == Long.MAX_VALUE) firstPkt = packetIndex
      if (lastPkt == Long.MIN_VALUE) lastPkt = packetIndex
      ReassembledFrame(
        bytes = buffer.copyOfRange(start, end),
        monotonicNs = latestMono,
        firstPacketIndex = firstPkt,
        lastPacketIndex = lastPkt,
        wasFragmented = spanCount > 1 || firstPkt != lastPkt,
        wasCoalesced = coalesced
      )
    }

    compactConsumed(cursor)
    return ReassemblyResult(frames, anomalies, size)
  }

  private fun compactConsumed(consumedBytes: Int) {
    if (consumedBytes <= 0) return
    val remaining = size - consumedBytes
    if (remaining > 0) {
      System.arraycopy(buffer, consumedBytes, buffer, 0, remaining)
      size = remaining
      val retained = ArrayList<ChunkSpan>()
      for (sp in spans) {
        if (sp.endOffset > consumedBytes) {
          sp.startOffset = (sp.startOffset - consumedBytes).coerceAtLeast(0)
          sp.endOffset = sp.endOffset - consumedBytes
          retained.add(sp)
        }
      }
      spans.clear()
      spans.addAll(retained)
    } else {
      size = 0
      spans.clear()
    }
  }

  private fun ensureCapacity(needed: Int) {
    if (needed <= buffer.size) return
    var nextCap = buffer.size
    while (nextCap < needed) nextCap = (nextCap * 2).coerceAtMost(maxBufferBytes)
    buffer = buffer.copyOf(nextCap.coerceAtLeast(needed))
  }

  private fun matchesBytes(offset: Int, prefix: ByteArray): Boolean {
    if (offset + prefix.size > size) return false
    for (i in prefix.indices) {
      if (buffer[offset + i] != prefix[i]) return false
    }
    return true
  }

  private fun findNextHeader(startOffset: Int): Int {
    var i = startOffset
    while (i + 4 <= size) {
      if (matchesBytes(i, AACP_COMMON_PREFIX) || matchesBytes(i, HANDSHAKE_ACK_PREFIX)) {
        return i
      }
      i++
    }
    return -1
  }

  private fun packetIndexForOffset(offset: Int, fallback: Long): Long {
    for (sp in spans) {
      if (offset >= sp.startOffset && offset < sp.endOffset) return sp.packetIndex
    }
    return fallback
  }

  companion object {
    private val AACP_COMMON_PREFIX = byteArrayOf(0x04, 0x00, 0x04, 0x00)
    private val HANDSHAKE_ACK_PREFIX = byteArrayOf(0x01, 0x00, 0x04, 0x00)
  }
}
