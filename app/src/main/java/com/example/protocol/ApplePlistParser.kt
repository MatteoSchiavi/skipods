package com.example.protocol

import android.util.Base64
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pure Kotlin parser for Apple XML plists and binary `bplist00` property lists
 * used inside RemoteHID DeviceConnect announcements.
 */
object ApplePlistParser {

  sealed class ParseResult {
    data class Parsed(
      val format: String,
      val values: Map<String, Any?>
    ) : ParseResult()

    data class Unrecognized(
      val format: String,
      val reason: String
    ) : ParseResult()
  }

  fun parseDictionary(payload: ByteArray): ParseResult {
    if (payload.isEmpty()) {
      return ParseResult.Unrecognized("EMPTY", "Empty DeviceConnect payload")
    }
    if (isBinaryPlist(payload)) {
      return parseBinaryPlist(payload)
    }
    val text = payload.toString(Charsets.UTF_8)
    if (text.contains("<plist", ignoreCase = true) || text.contains("<dict>", ignoreCase = true) || text.contains("<key>", ignoreCase = true)) {
      return parseXmlPlist(text)
    }
    return ParseResult.Unrecognized("UNKNOWN", "Neither XML plist nor bplist00 magic header")
  }

  fun isBinaryPlist(payload: ByteArray): Boolean {
    if (payload.size < 40) return false
    val magic = "bplist00"
    for (i in magic.indices) {
      if (payload[i].toInt().toChar() != magic[i]) return false
    }
    return true
  }

  private fun parseXmlPlist(xml: String): ParseResult {
    val map = linkedMapOf<String, Any?>()
    val pairRegex = Regex(
      "<key>\\s*([^<]+?)\\s*</key>\\s*(<(?:string|integer|data|real|true|false)[^>]*>(?:.*?)</(?:string|integer|data|real)>|<true\\s*/>|<false\\s*/>)",
      setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
    )
    for (m in pairRegex.findAll(xml)) {
      val key = m.groupValues[1].trim()
      val tag = m.groupValues[2].trim()
      when {
        tag.startsWith("<integer", ignoreCase = true) -> {
          val inner = tag.substringAfter(">").substringBeforeLast("<").trim()
          inner.toLongOrNull()?.let { map[key] = it }
        }
        tag.startsWith("<string", ignoreCase = true) -> {
          val inner = tag.substringAfter(">").substringBeforeLast("<").trim()
          map[key] = inner
        }
        tag.startsWith("<data", ignoreCase = true) -> {
          val inner = tag.substringAfter(">").substringBeforeLast("<").replace(Regex("\\s+"), "")
          runCatching { decodeBase64Flexible(inner) }.getOrNull()?.let { map[key] = it }
        }
        tag.startsWith("<real", ignoreCase = true) -> {
          val inner = tag.substringAfter(">").substringBeforeLast("<").trim()
          inner.toDoubleOrNull()?.let { map[key] = it }
        }
        tag.startsWith("<true", ignoreCase = true) -> map[key] = true
        tag.startsWith("<false", ignoreCase = true) -> map[key] = false
      }
    }
    return if (map.isNotEmpty()) {
      ParseResult.Parsed("XML_PLIST", map)
    } else {
      ParseResult.Unrecognized("XML_PLIST_EMPTY", "No plist dictionary keys matched")
    }
  }

  private fun parseBinaryPlist(data: ByteArray): ParseResult {
    return try {
      val trailerOffset = data.size - 32
      val offsetIntSize = data[trailerOffset + 6].toInt() and 0xFF
      val objectRefSize = data[trailerOffset + 7].toInt() and 0xFF
      val bb = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN)
      val numObjects = bb.getLong(trailerOffset + 8)
      val topObject = bb.getLong(trailerOffset + 16)
      val offsetTableOffset = bb.getLong(trailerOffset + 24)

      if (offsetIntSize !in listOf(1, 2, 4, 8) || objectRefSize !in listOf(1, 2, 4, 8)) {
        return ParseResult.Unrecognized("BPLIST00", "Unsupported int/ref size ($offsetIntSize/$objectRefSize)")
      }
      if (numObjects <= 0 || numObjects > 100_000 || offsetTableOffset < 8 || offsetTableOffset + numObjects * offsetIntSize > trailerOffset) {
        return ParseResult.Unrecognized("BPLIST00", "Invalid bplist00 trailer bounds")
      }

      val offsets = LongArray(numObjects.toInt()) { i ->
        readSizedUInt(data, (offsetTableOffset + i * offsetIntSize).toInt(), offsetIntSize)
      }

      val decoder = BinaryPlistObjectReader(data, offsets, objectRefSize)
      val root = decoder.readObject(topObject.toInt(), depth = 0)
      @Suppress("UNCHECKED_CAST")
      val dict = root as? Map<String, Any?>
        ?: return ParseResult.Unrecognized("BPLIST00", "Root object is not a dictionary")
      ParseResult.Parsed("BPLIST00", dict)
    } catch (t: Throwable) {
      ParseResult.Unrecognized("BPLIST00_ERROR", t.message ?: t.javaClass.simpleName)
    }
  }

  private class BinaryPlistObjectReader(
    private val data: ByteArray,
    private val offsets: LongArray,
    private val refSize: Int
  ) {
    fun readObject(objIdx: Int, depth: Int): Any? {
      if (depth > 32) error("bplist recursion limit")
      if (objIdx !in offsets.indices) error("bplist ref out of bounds: $objIdx")
      val pos = offsets[objIdx].toInt()
      if (pos < 8 || pos >= data.size) error("bplist offset out of bounds: $pos")

      val marker = data[pos].toInt() and 0xFF
      val objType = (marker ushr 4) and 0x0F
      val objInfo = marker and 0x0F

      return when (objType) {
        0x0 -> when (objInfo) {
          0x0 -> null
          0x8 -> false
          0x9 -> true
          else -> null
        }
        0x1 -> {
          val byteCount = 1 shl objInfo
          if (byteCount > 8 || pos + 1 + byteCount > data.size) error("Invalid bplist int")
          readSignedOrUInt(data, pos + 1, byteCount)
        }
        0x2 -> {
          val byteCount = 1 shl objInfo
          if (pos + 1 + byteCount > data.size) error("Invalid bplist real")
          val bb = ByteBuffer.wrap(data, pos + 1, byteCount).order(ByteOrder.BIG_ENDIAN)
          if (byteCount == 4) bb.float.toDouble() else if (byteCount == 8) bb.double else 0.0
        }
        0x4 -> {
          val (len, start) = readLengthAndOffset(pos, objInfo)
          if (start + len > data.size) error("Invalid bplist data")
          data.copyOfRange(start, start + len)
        }
        0x5 -> {
          val (len, start) = readLengthAndOffset(pos, objInfo)
          if (start + len > data.size) error("Invalid bplist ASCII string")
          String(data, start, len, Charsets.US_ASCII)
        }
        0x6 -> {
          val (count, start) = readLengthAndOffset(pos, objInfo)
          val byteLen = count * 2
          if (start + byteLen > data.size) error("Invalid bplist UTF-16 string")
          String(data, start, byteLen, Charsets.UTF_16BE)
        }
        0xA -> {
          val (count, start) = readLengthAndOffset(pos, objInfo)
          val list = ArrayList<Any?>(count)
          for (i in 0 until count) {
            val ref = readSizedUInt(data, start + i * refSize, refSize).toInt()
            list += readObject(ref, depth + 1)
          }
          list
        }
        0xD -> {
          val (count, start) = readLengthAndOffset(pos, objInfo)
          val map = linkedMapOf<String, Any?>()
          val valTableStart = start + count * refSize
          for (i in 0 until count) {
            val keyRef = readSizedUInt(data, start + i * refSize, refSize).toInt()
            val valRef = readSizedUInt(data, valTableStart + i * refSize, refSize).toInt()
            val k = readObject(keyRef, depth + 1)?.toString() ?: "key_$keyRef"
            val v = readObject(valRef, depth + 1)
            map[k] = v
          }
          map
        }
        else -> null
      }
    }

    private fun readLengthAndOffset(pos: Int, info: Int): Pair<Int, Int> {
      if (info != 0x0F) return info to (pos + 1)
      val nextMarker = data[pos + 1].toInt() and 0xFF
      if ((nextMarker ushr 4) != 0x1) error("Expected int object for extended bplist length")
      val intBytes = 1 shl (nextMarker and 0x0F)
      val len = readSizedUInt(data, pos + 2, intBytes).toInt()
      return len to (pos + 2 + intBytes)
    }
  }

  private fun readSizedUInt(buf: ByteArray, offset: Int, size: Int): Long {
    var acc = 0L
    for (i in 0 until size) {
      acc = (acc shl 8) or (buf[offset + i].toLong() and 0xFFL)
    }
    return acc
  }

  private fun readSignedOrUInt(buf: ByteArray, offset: Int, size: Int): Long {
    return when (size) {
      1 -> buf[offset].toLong() and 0xFFL
      2 -> ((buf[offset].toLong() and 0xFFL) shl 8) or (buf[offset + 1].toLong() and 0xFFL)
      4 -> ByteBuffer.wrap(buf, offset, 4).order(ByteOrder.BIG_ENDIAN).int.toLong()
      8 -> ByteBuffer.wrap(buf, offset, 8).order(ByteOrder.BIG_ENDIAN).long
      else -> readSizedUInt(buf, offset, size)
    }
  }

  private fun decodeBase64Flexible(b64: String): ByteArray {
    return try {
      Base64.decode(b64, Base64.DEFAULT)
    } catch (_: Throwable) {
      java.util.Base64.getDecoder().decode(b64)
    }
  }
}
