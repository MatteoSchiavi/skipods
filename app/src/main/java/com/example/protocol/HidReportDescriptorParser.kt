package com.example.protocol

import kotlin.math.pow

/**
 * USB/Bluetooth HID ReportDescriptor parser used to derive exact Input report field layouts,
 * bit widths, signedness, and physical unit scaling when specified in DeviceConnect announcements.
 * Never fabricates Q16/int16 fallback physical scaling when descriptor units are missing or vendor-defined.
 */
data class HidFieldLayout(
  val bitOffset: Int,
  val bitSize: Int,
  val isSigned: Boolean,
  val usagePage: Int,
  val usage: Int,
  val logicalMin: Long,
  val logicalMax: Long,
  val physicalMin: Long?,
  val physicalMax: Long?,
  val unitCode: Long?,
  val unitExponent: Int?,
  val verifiedScale: Double?,
  val verifiedUnitLabel: String?
)

data class HidInputReportLayout(
  val reportId: Int?,
  val hasReportIdPrefix: Boolean,
  val totalBits: Int,
  val totalBytes: Int,
  val fields: List<HidFieldLayout>,
  val hasVerifiedUnits: Boolean
)

data class ParsedHidDescriptor(
  val rawLength: Int,
  val reportsById: Map<Int, HidInputReportLayout>,
  val defaultInputLayout: HidInputReportLayout?,
  val parseNotes: String
)

object HidReportDescriptorParser {

  fun parse(descriptorBytes: ByteArray): ParsedHidDescriptor {
    if (descriptorBytes.isEmpty()) {
      return ParsedHidDescriptor(0, emptyMap(), null, "Empty HID ReportDescriptor")
    }

    var usagePage = 0
    var logicalMin = 0L
    var logicalMax = 0L
    var physicalMin: Long? = null
    var physicalMax: Long? = null
    var unitExponent: Int? = null
    var unitCode: Long? = null
    var reportSize = 0
    var reportCount = 0
    var reportId: Int? = null

    val localUsages = mutableListOf<Int>()
    var usageMin: Int? = null
    var usageMax: Int? = null

    data class GlobalState(
      val usagePage: Int,
      val logicalMin: Long,
      val logicalMax: Long,
      val physicalMin: Long?,
      val physicalMax: Long?,
      val unitExponent: Int?,
      val unitCode: Long?,
      val reportSize: Int,
      val reportCount: Int,
      val reportId: Int?
    )
    val stateStack = ArrayDeque<GlobalState>()
    val bitOffsetsByReportId = mutableMapOf<Int, Int>()
    val fieldsByReportId = mutableMapOf<Int, MutableList<HidFieldLayout>>()
    var usesExplicitReportId = false

    var i = 0
    while (i < descriptorBytes.size) {
      val prefix = descriptorBytes[i].toInt() and 0xFF
      if (prefix == 0xFE) {
        // Long item: [0xFE, dataLen, longTag, data...]
        if (i + 3 > descriptorBytes.size) break
        val longLen = descriptorBytes[i + 1].toInt() and 0xFF
        i += 3 + longLen
        continue
      }

      val bSizeCode = prefix and 0x03
      val dataLen = if (bSizeCode == 3) 4 else bSizeCode
      val bType = (prefix ushr 2) and 0x03
      val bTag = (prefix ushr 4) and 0x0F

      if (i + 1 + dataLen > descriptorBytes.size) break
      val unsignedVal = readUnsignedLe(descriptorBytes, i + 1, dataLen)
      val signedVal = readSignedLe(descriptorBytes, i + 1, dataLen)
      i += 1 + dataLen

      when (bType) {
        0 -> { // Main item
          when (bTag) {
            0x8 -> { // Input
              val flags = unsignedVal.toInt()
              val isConstant = (flags and 0x01) != 0
              val ridKey = reportId ?: -1
              var curBitOffset = bitOffsetsByReportId[ridKey] ?: 0
              val fields = fieldsByReportId.getOrPut(ridKey) { mutableListOf() }

              if (reportSize > 0 && reportCount > 0) {
                for (c in 0 until reportCount) {
                  if (!isConstant) {
                    val u = when {
                      c < localUsages.size -> localUsages[c]
                      localUsages.isNotEmpty() -> localUsages.last()
                      usageMin != null && usageMax != null ->
                        (usageMin!! + c).coerceAtMost(usageMax!!)
                      else -> 0
                    }
                    val pMin = physicalMin
                    val pMax = physicalMax
                    val exp = unitExponent
                    val uCode = unitCode
                    val scaleAndUnit = deriveVerifiedScale(
                      logicalMin = logicalMin,
                      logicalMax = logicalMax,
                      physicalMin = pMin,
                      physicalMax = pMax,
                      unitCode = uCode,
                      unitExponent = exp,
                      usagePage = usagePage
                    )
                    fields += HidFieldLayout(
                      bitOffset = curBitOffset,
                      bitSize = reportSize,
                      isSigned = logicalMin < 0L,
                      usagePage = usagePage,
                      usage = u,
                      logicalMin = logicalMin,
                      logicalMax = logicalMax,
                      physicalMin = pMin,
                      physicalMax = pMax,
                      unitCode = uCode,
                      unitExponent = exp,
                      verifiedScale = scaleAndUnit?.first,
                      verifiedUnitLabel = scaleAndUnit?.second
                    )
                  }
                  curBitOffset += reportSize
                }
                bitOffsetsByReportId[ridKey] = curBitOffset
              }
              localUsages.clear()
              usageMin = null
              usageMax = null
            }
            else -> {
              localUsages.clear()
              usageMin = null
              usageMax = null
            }
          }
        }
        1 -> { // Global item
          when (bTag) {
            0x0 -> usagePage = unsignedVal.toInt()
            0x1 -> logicalMin = signedVal
            0x2 -> logicalMax = if (logicalMin < 0L) signedVal else unsignedVal
            0x3 -> physicalMin = signedVal
            0x4 -> physicalMax = if ((physicalMin ?: 0L) < 0L) signedVal else unsignedVal
            0x5 -> {
              // 4-bit two's complement HID unit exponent
              val nibble = (unsignedVal.toInt() and 0x0F)
              unitExponent = if (nibble >= 8) nibble - 16 else nibble
            }
            0x6 -> unitCode = unsignedVal
            0x7 -> reportSize = unsignedVal.toInt()
            0x8 -> {
              reportId = unsignedVal.toInt()
              usesExplicitReportId = true
            }
            0x9 -> reportCount = unsignedVal.toInt()
            0xA -> stateStack.addLast(
              GlobalState(usagePage, logicalMin, logicalMax, physicalMin, physicalMax, unitExponent, unitCode, reportSize, reportCount, reportId)
            )
            0xB -> stateStack.removeLastOrNull()?.let { st ->
              usagePage = st.usagePage
              logicalMin = st.logicalMin
              logicalMax = st.logicalMax
              physicalMin = st.physicalMin
              physicalMax = st.physicalMax
              unitExponent = st.unitExponent
              unitCode = st.unitCode
              reportSize = st.reportSize
              reportCount = st.reportCount
              reportId = st.reportId
            }
          }
        }
        2 -> { // Local item
          when (bTag) {
            0x0 -> localUsages += unsignedVal.toInt()
            0x1 -> usageMin = unsignedVal.toInt()
            0x2 -> usageMax = unsignedVal.toInt()
          }
        }
      }
    }

    val reports = linkedMapOf<Int, HidInputReportLayout>()
    for ((ridKey, fields) in fieldsByReportId) {
      val totalBits = bitOffsetsByReportId[ridKey] ?: 0
      val totalBytes = (totalBits + 7) / 8
      val rid = if (ridKey >= 0) ridKey else null
      val hasVerified = fields.any { it.verifiedScale != null }
      reports[ridKey] = HidInputReportLayout(
        reportId = rid,
        hasReportIdPrefix = usesExplicitReportId && rid != null,
        totalBits = totalBits,
        totalBytes = totalBytes,
        fields = fields,
        hasVerifiedUnits = hasVerified
      )
    }

    val defaultLayout = reports.values.firstOrNull { it.fields.isNotEmpty() } ?: reports.values.firstOrNull()
    val notes = "reports=${reports.size}, defaultBits=${defaultLayout?.totalBits ?: 0}, verifiedUnits=${defaultLayout?.hasVerifiedUnits ?: false}"
    return ParsedHidDescriptor(descriptorBytes.size, reports, defaultLayout, notes)
  }

  private fun deriveVerifiedScale(
    logicalMin: Long,
    logicalMax: Long,
    physicalMin: Long?,
    physicalMax: Long?,
    unitCode: Long?,
    unitExponent: Int?,
    usagePage: Int
  ): Pair<Double, String>? {
    if (usagePage >= 0xFF00) return null // Vendor-defined usage page -> unverified
    if (physicalMin == null || physicalMax == null) return null
    val logicalSpan = (logicalMax - logicalMin).toDouble()
    val physicalSpan = (physicalMax - physicalMin).toDouble()
    if (logicalSpan <= 0.0 || physicalSpan == 0.0) return null
    val exp = unitExponent ?: 0
    val unitFactor = 10.0.pow(exp.toDouble())
    val scale = (physicalSpan / logicalSpan) * unitFactor
    val unitLabel = when ((unitCode ?: 0L).toInt()) {
      0xE011 -> "m/s^2"
      0xF012 -> "rad/s"
      0x12 -> "rad"
      0x14 -> "deg"
      else -> "hid_unit_0x${(unitCode ?: 0L).toString(16)}"
    }
    return scale to unitLabel
  }

  fun readSignedIntBits(bytes: ByteArray, bitOffset: Int, bitSize: Int, isSigned: Boolean): Long? {
    if (bitSize <= 0 || bitSize > 32) return null
    val startByte = bitOffset / 8
    val endByte = (bitOffset + bitSize - 1) / 8
    if (endByte >= bytes.size) return null

    var raw = 0L
    var shift = 0
    for (b in startByte..endByte) {
      raw = raw or ((bytes[b].toLong() and 0xFFL) shl shift)
      shift += 8
    }
    val intraOffset = bitOffset % 8
    var value = (raw ushr intraOffset) and ((1L shl bitSize) - 1L)
    if (isSigned && (value and (1L shl (bitSize - 1))) != 0L) {
      value = value or (-1L shl bitSize)
    }
    return value
  }

  private fun readUnsignedLe(buf: ByteArray, offset: Int, len: Int): Long {
    var acc = 0L
    for (k in 0 until len) {
      acc = acc or ((buf[offset + k].toLong() and 0xFFL) shl (k * 8))
    }
    return acc
  }

  private fun readSignedLe(buf: ByteArray, offset: Int, len: Int): Long {
    if (len == 0) return 0L
    var acc = readUnsignedLe(buf, offset, len)
    val signBit = 1L shl (len * 8 - 1)
    if ((acc and signBit) != 0L) {
      acc = acc or (-1L shl (len * 8))
    }
    return acc
  }
}
