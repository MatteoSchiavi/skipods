package com.example.protocol

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

enum class InputReportOutcome {
  PROPAGATED,
  UNCHANGED,
  REJECTED
}

/**
 * Manages the Apple Accessory Protocol (AAP/AACP) state machine, RemoteHID service discovery,
 * automatic devmotion6 activation triggers, and granular InputReport/SetReport/GetReport diagnostics.
 */
class AapSession(
  val registry: RemoteHidDeviceRegistry,
  private val onLog: (String) -> Unit
) {
  private val _state = MutableStateFlow(AapSessionState.DISCONNECTED)
  val state: StateFlow<AapSessionState> = _state.asStateFlow()

  private val _battery = MutableStateFlow<BatteryNotification?>(null)
  val battery: StateFlow<BatteryNotification?> = _battery.asStateFlow()

  private val _primarySide = MutableStateFlow(EarbudSide.UNKNOWN)
  val primarySide: StateFlow<EarbudSide> = _primarySide.asStateFlow()

  private val _decoderErrors = MutableStateFlow(0L)
  val decoderErrors: StateFlow<Long> = _decoderErrors.asStateFlow()

  private val _diagnosticsSnapshot = MutableStateFlow(AapDiagnosticsSnapshot())
  val diagnosticsSnapshot: StateFlow<AapDiagnosticsSnapshot> = _diagnosticsSnapshot.asStateFlow()

  private val txGeneration = AtomicInteger(0)
  private val inputSeqCounter = AtomicLong(0)

  @Volatile
  var onActivationRequested: ((VirtualHidDevice, String) -> Unit)? = null

  @Volatile
  var onPrimarySideChanged: ((EarbudSide, Int) -> Unit)? = null

  fun nextGeneration(): Int = txGeneration.incrementAndGet() and 0xFF

  fun setState(newState: AapSessionState) {
    _state.value = newState
    onLog("AAP state -> ${newState.name}")
  }

  fun reset() {
    txGeneration.set(0)
    inputSeqCounter.set(0)
    registry.clear()
    _battery.value = null
    _primarySide.value = EarbudSide.UNKNOWN
    _decoderErrors.value = 0L
    _diagnosticsSnapshot.value = AapDiagnosticsSnapshot()
    _state.value = AapSessionState.DISCONNECTED
  }

  fun recordHandshakeSent(bytes: ByteArray) {
    _diagnosticsSnapshot.value = _diagnosticsSnapshot.value.copy(
      handshakeSentHex = bytes.toHex()
    )
  }

  fun recordSetFeaturesSent(bytes: ByteArray) {
    _diagnosticsSnapshot.value = _diagnosticsSnapshot.value.copy(
      setFeaturesSentHex = bytes.toHex()
    )
  }

  fun recordEnableNotificationsSent(bytes: ByteArray) {
    _diagnosticsSnapshot.value = _diagnosticsSnapshot.value.copy(
      enableNotificationsSentHex = bytes.toHex()
    )
  }

  fun recordHostConnectSent(bytes: ByteArray, generation: Int) {
    _diagnosticsSnapshot.value = _diagnosticsSnapshot.value.copy(
      hostConnectSentHex = bytes.toHex(),
      hostConnectGeneration = generation
    )
  }

  fun recordSetReportSent(targetDescription: String, bytes: ByteArray) {
    _diagnosticsSnapshot.value = _diagnosticsSnapshot.value.copy(
      lastSetReportTarget = targetDescription,
      lastSetReportTxHex = bytes.toHex()
    )
  }

  fun recordGetReportSent(bytes: ByteArray) {
    _diagnosticsSnapshot.value = _diagnosticsSnapshot.value.copy(
      lastGetReportTxHex = bytes.toHex()
    )
  }

  fun recordInputReportOutcome(
    outcome: InputReportOutcome,
    detailReason: String? = null
  ) {
    val cur = _diagnosticsSnapshot.value
    val nextErrors = if (outcome == InputReportOutcome.REJECTED && detailReason != null) {
      (cur.recentDecoderErrors + detailReason).takeLast(20)
    } else {
      cur.recentDecoderErrors
    }
    _diagnosticsSnapshot.value = when (outcome) {
      InputReportOutcome.PROPAGATED -> cur.copy(
        decodedPropagatedInputReports = cur.decodedPropagatedInputReports + 1,
        recentDecoderErrors = nextErrors
      )
      InputReportOutcome.UNCHANGED -> cur.copy(
        decodedUnchangedInputReports = cur.decodedUnchangedInputReports + 1,
        recentDecoderErrors = nextErrors
      )
      InputReportOutcome.REJECTED -> cur.copy(
        rejectedInputReports = cur.rejectedInputReports + 1,
        recentDecoderErrors = nextErrors
      )
    }
  }

  fun handleIncomingPacket(packet: ByteArray, monotonicNs: Long): List<RemoteHidSubPacket> {
    if (packet.size < 4) return emptyList()

    // Handshake ACK: 01 00 04 00 ...
    if (packet.startsWith(AapProtocolConstants.OPCODE_HANDSHAKE_ACK_PREFIX)) {
      _diagnosticsSnapshot.value = _diagnosticsSnapshot.value.copy(
        handshakeAckReceived = true,
        handshakeAckHex = packet.toHex()
      )
      if (_state.value == AapSessionState.HANDSHAKE_SENT || _state.value == AapSessionState.SOCKET_OPEN) {
        setState(AapSessionState.HANDSHAKE_ACKED)
      }
      return emptyList()
    }

    // Battery status notification: 04 00 04 00 04 00 ...
    if (packet.startsWith(AapProtocolConstants.OPCODE_BATTERY_PREFIX)) {
      parseBatteryNotification(packet)?.let { _battery.value = it }
      return emptyList()
    }

    // Primary earbud / role notification: 04 00 04 00 08 00 ...
    if (packet.startsWith(AapProtocolConstants.OPCODE_PRIMARY_EARBUD_PREFIX) && packet.size >= 8) {
      val roleByte = packet[6].toInt() and 0xFF
      val detectedPrimary = when (roleByte) {
        0x01 -> EarbudSide.LEFT
        0x02 -> EarbudSide.RIGHT
        else -> EarbudSide.UNKNOWN
      }
      if (detectedPrimary != EarbudSide.UNKNOWN && detectedPrimary != _primarySide.value) {
        _primarySide.value = detectedPrimary
        val seg = registry.startNewSegment()
        onLog("AAP primary earbud switched -> ${detectedPrimary.label} (segment=$seg)")
        onPrimarySideChanged?.invoke(detectedPrimary, seg)
        // Re-activate devmotion6 stream after primary earbud change (Task 5)
        registry.findDevmotion6Devices().forEach { dev ->
          onActivationRequested?.invoke(dev, "Primary earbud change (${detectedPrimary.label})")
        }
      }
      return emptyList()
    }

    // RemoteHID frame: 04 00 04 00 17 00 ...
    if (RemoteHidDecoder.isRemoteHidAacpFrame(packet)) {
      return when (val decoded = RemoteHidDecoder.decodeAacpFrame(packet)) {
        is RemoteHidDecodeResult.Success -> {
          for (sub in decoded.subPackets) {
            when (sub.kind) {
              RemoteHidKind.HOST_OR_DEVICE_CONNECT -> {
                val info = RemoteHidDecoder.parseDeviceConnect(sub)
                if (info != null) {
                  val dev = registry.registerDeviceConnect(info, monotonicNs)
                  onLog(
                    "DeviceConnect: id=${dev.deviceId} (raw=${dev.rawDeviceId}) " +
                      "AccessoryService=${dev.accessoryService ?: dev.serviceName} " +
                      "loc=${dev.locationId} side=${dev.side.label} sideFlag=0x${dev.headerSideFlag.toString(16)} " +
                      "descLen=${dev.descriptorLength}B maxRpt=${dev.maxReportSize} fmt=${dev.descriptorFormat}"
                  )
                  if (dev.descriptorFormat.startsWith("UNKNOWN") ||
                    dev.descriptorFormat.startsWith("BPLIST00_ERROR") ||
                    dev.descriptorFormat.startsWith("XML_PLIST_EMPTY")
                  ) {
                    val cur = _diagnosticsSnapshot.value
                    val note = "id=${dev.deviceId} fmt=${dev.descriptorFormat} hex=${dev.rawPayloadPreview}"
                    _diagnosticsSnapshot.value = cur.copy(
                      unrecognizedDescriptors = (cur.unrecognizedDescriptors + note).takeLast(20)
                    )
                    onLog("Unrecognized DeviceConnect descriptor preserved: $note")
                  }
                  if (_state.value != AapSessionState.STREAMING) {
                    setState(AapSessionState.SENSORS_READY)
                  }
                  if (dev.isDevmotion6) {
                    onActivationRequested?.invoke(dev, "DeviceConnect devmotion6 (id=${dev.deviceId})")
                  }
                }
              }

              RemoteHidKind.DEVICE_DISCONNECT -> {
                registry.unregisterDevice(sub.deviceId)
                onLog("DeviceDisconnect: id=${sub.deviceId}")
              }

              RemoteHidKind.DEVICE_CONFIRM_CONNECT -> {
                onLog("DeviceConfirmConnect: id=${sub.deviceId} sideFlag=0x${sub.headerSideFlag.toString(16)}")
              }

              RemoteHidKind.SET_REPORT -> {
                val respHex = sub.payload.toHex()
                val cur = _diagnosticsSnapshot.value
                _diagnosticsSnapshot.value = cur.copy(
                  setReportResponseCount = cur.setReportResponseCount + 1,
                  lastSetReportResponseHex = "dev=${sub.deviceId} isResp=${sub.isResponse} status=${sub.statusByte} rptId=${sub.reportId} payload=[$respHex]",
                  lastSetReportStatusByte = sub.statusByte
                )
                onLog(
                  "SetReport response: dev=${sub.deviceId} isResp=${sub.isResponse} " +
                    "hasStatus=${sub.hasStatus} status=${sub.statusByte} payload=$respHex"
                )
              }

              RemoteHidKind.GET_REPORT -> {
                val respHex = sub.payload.toHex()
                val parsedInterval = extractGetReportIntervalUs(sub.payload)
                val cur = _diagnosticsSnapshot.value
                _diagnosticsSnapshot.value = cur.copy(
                  getReportResponseCount = cur.getReportResponseCount + 1,
                  lastGetReportResponseHex = "dev=${sub.deviceId} isResp=${sub.isResponse} status=${sub.statusByte} rptId=${sub.reportId} payload=[$respHex]",
                  lastGetReportVerifiedIntervalUs = parsedInterval ?: cur.lastGetReportVerifiedIntervalUs
                )
                onLog(
                  "GetReport response: dev=${sub.deviceId} isResp=${sub.isResponse} " +
                    "status=${sub.statusByte} parsedIntervalUs=$parsedInterval payload=$respHex"
                )
              }

              RemoteHidKind.INPUT_REPORT -> {
                val seq = inputSeqCounter.incrementAndGet()
                val cur = _diagnosticsSnapshot.value
                val firstTen = if (cur.firstTenRawInputReports.size < 10) {
                  val entry = RawInputReportDiagnostic(
                    sequenceIndex = seq,
                    monotonicNs = monotonicNs,
                    deviceId = sub.deviceId,
                    rawDeviceId = sub.rawDeviceId,
                    sideLabel = sub.sideFromDeviceIdBit.label,
                    hasTimestamp = sub.hasTimestamp,
                    reportId = sub.reportId,
                    payloadLength = sub.payload.size,
                    payloadHex = sub.payload.toHex(),
                    outcome = "RECEIVED"
                  )
                  cur.firstTenRawInputReports + entry
                } else {
                  cur.firstTenRawInputReports
                }
                _diagnosticsSnapshot.value = cur.copy(
                  totalInputReportsReceived = cur.totalInputReportsReceived + 1,
                  firstTenRawInputReports = firstTen
                )
                if (seq <= 10L) {
                  onLog(
                    "InputReport #$seq: devId=${sub.deviceId} (raw=${sub.rawDeviceId}) " +
                      "side=${sub.sideFromDeviceIdBit.label} hasTs=${sub.hasTimestamp} " +
                      "rptId=${sub.reportId} len=${sub.payload.size}B hex=${sub.payload.take(24).joinToString(" ") { "%02X".format(it) }}"
                  )
                }
                if (_state.value != AapSessionState.STREAMING) {
                  setState(AapSessionState.STREAMING)
                }
              }

              else -> Unit
            }
          }
          decoded.subPackets
        }

        is RemoteHidDecodeResult.Malformed -> {
          _decoderErrors.value = _decoderErrors.value + 1
          val cur = _diagnosticsSnapshot.value
          val errMsg = "${decoded.reason} (rawLen=${decoded.rawLength})"
          _diagnosticsSnapshot.value = cur.copy(
            rejectedInputReports = cur.rejectedInputReports + 1,
            recentDecoderErrors = (cur.recentDecoderErrors + errMsg).takeLast(20)
          )
          onLog("RemoteHID decode error: $errMsg")
          emptyList()
        }
      }
    }
    return emptyList()
  }

  private fun extractGetReportIntervalUs(payload: ByteArray): Int? {
    // GetReport response formats: [reportType, reportId, u32 LE interval] (6B) or [reportId, u32 LE interval] (5B) or [u32 LE interval] (4B)
    return when {
      payload.size >= 6 -> ByteBuffer.wrap(payload, 2, 4).order(ByteOrder.LITTLE_ENDIAN).int
      payload.size == 5 -> ByteBuffer.wrap(payload, 1, 4).order(ByteOrder.LITTLE_ENDIAN).int
      payload.size == 4 -> ByteBuffer.wrap(payload, 0, 4).order(ByteOrder.LITTLE_ENDIAN).int
      else -> null
    }
  }

  private fun parseBatteryNotification(packet: ByteArray): BatteryNotification? {
    if (packet.size < 12) return null
    val count = packet[6].toInt() and 0xFF
    var offset = 7
    var leftPct: Int? = null
    var leftChg: Boolean? = null
    var rightPct: Int? = null
    var rightChg: Boolean? = null
    var casePct: Int? = null
    var caseChg: Boolean? = null

    repeat(count) {
      if (offset + 5 > packet.size) return@repeat
      val podType = packet[offset].toInt() and 0xFF
      val rawLevel = packet[offset + 2].toInt() and 0xFF
      val status = packet[offset + 3].toInt() and 0xFF
      val pct = if (rawLevel in 0..100) rawLevel else null
      val charging = (status and 0x01) == 1
      when (podType) {
        0x04 -> {
          leftPct = pct
          leftChg = charging
        }
        0x02 -> {
          rightPct = pct
          rightChg = charging
        }
        0x08 -> {
          casePct = pct
          caseChg = charging
        }
      }
      offset += 5
    }
    return BatteryNotification(leftPct, leftChg, rightPct, rightChg, casePct, caseChg)
  }

  private fun ByteArray.startsWith(prefix: ByteArray): Boolean {
    if (this.size < prefix.size) return false
    for (i in prefix.indices) {
      if (this[i] != prefix[i]) return false
    }
    return true
  }

  private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
}
