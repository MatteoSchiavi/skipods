package com.example.protocol

import com.example.sensors.OperatingMode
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
 * Manages the Apple Accessory Protocol (AAP/AACP) state machine, bounded AACP frame reassembly,
 * RemoteHID active-segment service discovery, and reception-time identity resolution.
 * Supports OperatingMode switching (DEEP_DIAGNOSTICS vs SKI_ENDURANCE) to avoid per-packet
 * hex string formatting and StateFlow copying during endurance recording.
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

  val frameReassembler = AacpFrameReassembler()

  private val txGeneration = AtomicInteger(0)
  private val inputSeqCounter = AtomicLong(0)

  // Atomic hot-path counters (never allocate or copy StateFlow per packet in endurance mode)
  private val totalInputReports = AtomicLong(0)
  private val propagatedInputReports = AtomicLong(0)
  private val unchangedInputReports = AtomicLong(0)
  private val rejectedInputReports = AtomicLong(0)
  private val reassembledFrameCounter = AtomicLong(0)
  private val fragmentedFrameCounter = AtomicLong(0)
  private val coalescedFrameCounter = AtomicLong(0)
  private val resyncEventCounter = AtomicLong(0)
  private val primarySwitchCounter = AtomicLong(0)
  private val setReportResponseCounter = AtomicLong(0)
  private val getReportResponseCounter = AtomicLong(0)
  private val decoderErrorCounter = AtomicLong(0)
  private val lifetimeDecoderErrorCounter = AtomicLong(0)
  val totalDecoderErrors: Long get() = lifetimeDecoderErrorCounter.get()

  @Volatile
  var operatingMode: OperatingMode = OperatingMode.DEEP_DIAGNOSTICS

  // Metadata fields updated infrequently or under lock
  @Volatile private var handshakeSentHex: String? = null
  @Volatile private var handshakeAckReceived: Boolean = false
  @Volatile private var handshakeAckHex: String? = null
  @Volatile private var setFeaturesSentHex: String? = null
  @Volatile private var enableNotificationsSentHex: String? = null
  @Volatile private var hostConnectSentHex: String? = null
  @Volatile private var hostConnectGeneration: Int? = null
  @Volatile private var lastSetReportTarget: String? = null
  @Volatile private var lastSetReportTxHex: String? = null
  @Volatile private var lastSetReportResponseHex: String? = null
  @Volatile private var lastSetReportStatusByte: Int? = null
  @Volatile private var lastGetReportTxHex: String? = null
  @Volatile private var lastGetReportResponseHex: String? = null
  @Volatile private var lastGetReportVerifiedIntervalUs: Int? = null

  private val firstTenLock = Any()
  private val firstTenReports = ArrayList<RawInputReportDiagnostic>(10)
  private val unrecognizedDescriptors = ArrayDeque<String>(20)
  private val recentErrors = ArrayDeque<String>(20)

  @Volatile
  var onActivationRequested: ((VirtualHidDevice, String) -> Unit)? = null

  @Volatile
  var onUnannouncedDeviceConfirm: ((Int) -> Unit)? = null

  @Volatile
  var onPrimarySideChanged: ((EarbudSide, Int, Int) -> Unit)? = null

  @Volatile
  var onReassembledFrame: ((AacpFrameReassembler.ReassembledFrame) -> Unit)? = null

  fun nextGeneration(): Int = txGeneration.incrementAndGet() and 0xFF

  fun setState(newState: AapSessionState) {
    _state.value = newState
    onLog("AAP state -> ${newState.name}")
  }

  fun reset() {
    txGeneration.set(0)
    inputSeqCounter.set(0)
    totalInputReports.set(0)
    propagatedInputReports.set(0)
    unchangedInputReports.set(0)
    rejectedInputReports.set(0)
    reassembledFrameCounter.set(0)
    fragmentedFrameCounter.set(0)
    coalescedFrameCounter.set(0)
    resyncEventCounter.set(0)
    primarySwitchCounter.set(0)
    setReportResponseCounter.set(0)
    getReportResponseCounter.set(0)
    decoderErrorCounter.set(0)
    handshakeSentHex = null
    handshakeAckReceived = false
    handshakeAckHex = null
    setFeaturesSentHex = null
    enableNotificationsSentHex = null
    hostConnectSentHex = null
    hostConnectGeneration = null
    lastSetReportTarget = null
    lastSetReportTxHex = null
    lastSetReportResponseHex = null
    lastSetReportStatusByte = null
    lastGetReportTxHex = null
    lastGetReportResponseHex = null
    lastGetReportVerifiedIntervalUs = null
    synchronized(firstTenLock) {
      firstTenReports.clear()
      unrecognizedDescriptors.clear()
      recentErrors.clear()
    }
    frameReassembler.reset()
    registry.clear()
    _battery.value = null
    _primarySide.value = EarbudSide.UNKNOWN
    _decoderErrors.value = 0L
    _diagnosticsSnapshot.value = AapDiagnosticsSnapshot()
    _state.value = AapSessionState.DISCONNECTED
  }

  fun recordHandshakeSent(bytes: ByteArray) {
    handshakeSentHex = bytes.toHex()
    publishDiagnosticsSnapshot()
  }

  fun recordSetFeaturesSent(bytes: ByteArray) {
    setFeaturesSentHex = bytes.toHex()
    publishDiagnosticsSnapshot()
  }

  fun recordEnableNotificationsSent(bytes: ByteArray) {
    enableNotificationsSentHex = bytes.toHex()
    publishDiagnosticsSnapshot()
  }

  fun recordHostConnectSent(bytes: ByteArray, generation: Int) {
    hostConnectSentHex = bytes.toHex()
    hostConnectGeneration = generation
    publishDiagnosticsSnapshot()
  }

  fun recordSetReportSent(targetDescription: String, bytes: ByteArray) {
    lastSetReportTarget = targetDescription
    lastSetReportTxHex = bytes.toHex()
    publishDiagnosticsSnapshot()
  }

  fun recordGetReportSent(bytes: ByteArray) {
    lastGetReportTxHex = bytes.toHex()
    publishDiagnosticsSnapshot()
  }

  fun recordInputReportOutcome(
    outcome: InputReportOutcome,
    detailReason: String? = null
  ) {
    when (outcome) {
      InputReportOutcome.PROPAGATED -> propagatedInputReports.incrementAndGet()
      InputReportOutcome.UNCHANGED -> unchangedInputReports.incrementAndGet()
      InputReportOutcome.REJECTED -> {
        rejectedInputReports.incrementAndGet()
        if (detailReason != null) {
          synchronized(firstTenLock) {
            if (recentErrors.size >= 20) recentErrors.removeFirst()
            recentErrors.addLast(detailReason)
          }
        }
      }
    }
    if (operatingMode == OperatingMode.DEEP_DIAGNOSTICS && outcome == InputReportOutcome.REJECTED) {
      publishDiagnosticsSnapshot()
    }
  }

  /**
   * Builds and publishes an atomic coherent snapshot of diagnostics without per-packet allocation overhead
   * during SKI_ENDURANCE mode. Invoked once per second by coordinator/ViewModel and on control events.
   */
  fun publishDiagnosticsSnapshot(): AapDiagnosticsSnapshot {
    val snap = synchronized(firstTenLock) {
      AapDiagnosticsSnapshot(
        handshakeSentHex = handshakeSentHex,
        handshakeAckReceived = handshakeAckReceived,
        handshakeAckHex = handshakeAckHex,
        setFeaturesSentHex = setFeaturesSentHex,
        enableNotificationsSentHex = enableNotificationsSentHex,
        hostConnectSentHex = hostConnectSentHex,
        hostConnectGeneration = hostConnectGeneration,
        lastSetReportTarget = lastSetReportTarget,
        lastSetReportTxHex = lastSetReportTxHex,
        setReportResponseCount = setReportResponseCounter.get(),
        lastSetReportResponseHex = lastSetReportResponseHex,
        lastSetReportStatusByte = lastSetReportStatusByte,
        lastGetReportTxHex = lastGetReportTxHex,
        getReportResponseCount = getReportResponseCounter.get(),
        lastGetReportResponseHex = lastGetReportResponseHex,
        lastGetReportVerifiedIntervalUs = lastGetReportVerifiedIntervalUs,
        totalInputReportsReceived = totalInputReports.get(),
        rejectedInputReports = rejectedInputReports.get(),
        decodedUnchangedInputReports = unchangedInputReports.get(),
        decodedPropagatedInputReports = propagatedInputReports.get(),
        reassembledAacpFrames = reassembledFrameCounter.get(),
        fragmentedAacpFrames = fragmentedFrameCounter.get(),
        coalescedAacpFrames = coalescedFrameCounter.get(),
        reassemblyResyncEvents = resyncEventCounter.get(),
        primarySwitchCount = primarySwitchCounter.get(),
        connectionSegmentId = registry.currentSegmentId(),
        sensorSegmentId = registry.currentSensorSegmentId(),
        firstTenRawInputReports = firstTenReports.toList(),
        unrecognizedDescriptors = unrecognizedDescriptors.toList(),
        recentDecoderErrors = recentErrors.toList()
      )
    }
    _decoderErrors.value = decoderErrorCounter.get()
    _diagnosticsSnapshot.value = snap
    return snap
  }

  /**
   * Ingests a raw socket read chunk through bounded AACP frame reassembly and processes every
   * complete logical AACP frame sequentially, resolving earbud identity immutably at reception time.
   */
  fun handleIncomingChunk(
    chunk: ByteArray,
    monotonicNs: Long,
    rawPacketIndex: Long
  ): List<DispatchedRemoteHidReport> {
    if (chunk.isEmpty()) return emptyList()
    val reassembly = frameReassembler.ingestChunk(chunk, monotonicNs, rawPacketIndex)
    if (reassembly.anomalies.isNotEmpty()) {
      resyncEventCounter.addAndGet(reassembly.anomalies.size.toLong())
      reassembly.anomalies.forEach { anomaly ->
        val errMsg = "Reassembly resync (pkt=#${anomaly.packetIndex}): ${anomaly.reason}"
        synchronized(firstTenLock) {
          if (recentErrors.size >= 20) recentErrors.removeFirst()
          recentErrors.addLast(errMsg)
        }
        onLog(errMsg)
      }
      if (operatingMode == OperatingMode.DEEP_DIAGNOSTICS) {
        publishDiagnosticsSnapshot()
      }
    }
    if (reassembly.frames.isEmpty()) return emptyList()

    val dispatched = ArrayList<DispatchedRemoteHidReport>(reassembly.frames.size)
    for (frame in reassembly.frames) {
      reassembledFrameCounter.incrementAndGet()
      if (frame.wasFragmented) fragmentedFrameCounter.incrementAndGet()
      if (frame.wasCoalesced) coalescedFrameCounter.incrementAndGet()
      onReassembledFrame?.invoke(frame)
      dispatched += handleLogicalFrame(frame)
    }
    return dispatched
  }

  /**
   * Convenience wrapper for single logical packet tests.
   */
  fun handleIncomingPacket(
    packet: ByteArray,
    monotonicNs: Long,
    rawPacketIndex: Long = 0L
  ): List<DispatchedRemoteHidReport> {
    return handleLogicalFrame(
      AacpFrameReassembler.ReassembledFrame(
        bytes = packet,
        monotonicNs = monotonicNs,
        firstPacketIndex = rawPacketIndex,
        lastPacketIndex = rawPacketIndex,
        wasFragmented = false,
        wasCoalesced = false
      )
    )
  }

  private fun handleLogicalFrame(frame: AacpFrameReassembler.ReassembledFrame): List<DispatchedRemoteHidReport> {
    val packet = frame.bytes
    val monotonicNs = frame.monotonicNs
    val rawPacketIndex = frame.lastPacketIndex
    if (packet.size < 4) return emptyList()

    // Handshake ACK: 01 00 04 00 ...
    if (packet.startsWith(AapProtocolConstants.OPCODE_HANDSHAKE_ACK_PREFIX)) {
      handshakeAckReceived = true
      handshakeAckHex = packet.toHex()
      if (_state.value == AapSessionState.HANDSHAKE_SENT || _state.value == AapSessionState.SOCKET_OPEN) {
        setState(AapSessionState.HANDSHAKE_ACKED)
      }
      publishDiagnosticsSnapshot()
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
        val previousPrimary = _primarySide.value
        _primarySide.value = detectedPrimary
        primarySwitchCounter.incrementAndGet()
        // CRITICAL IDENTITY FIX: Invalidate obsolete active DeviceConnect associations immediately
        // and advance sensor segment; wait for new DeviceConnect before classifying samples.
        val active = registry.activeDevices.value
        val confirmedInitialRole = previousPrimary == EarbudSide.UNKNOWN && active.isNotEmpty() &&
          active.all { it.side == detectedPrimary }
        val newSensorSeg = if (confirmedInitialRole) registry.currentSensorSegmentId()
                         else registry.invalidateActiveForPrimarySwitch()
        val connSeg = registry.currentSegmentId()
        val action = if (confirmedInitialRole) "matching active associations retained" else "awaiting fresh DeviceConnect"
        onLog("AAP primary earbud -> ${detectedPrimary.label} (connSeg=$connSeg, sensorSeg=$newSensorSeg; $action)")
        onPrimarySideChanged?.invoke(detectedPrimary, connSeg, newSensorSeg)
        publishDiagnosticsSnapshot()
      }
      return emptyList()
    }

    // RemoteHID frame: 04 00 04 00 17 00 ...
    if (RemoteHidDecoder.isRemoteHidAacpFrame(packet)) {
      val descriptor = ByteBuffer.wrap(packet, 6, 4).order(ByteOrder.LITTLE_ENDIAN).int
      // The captured 0x400 channel has a different layout. Its bytes are still recorded.
      if (descriptor == AapProtocolConstants.RTBUDDY_DESCRIPTOR_NON_SENSOR) return emptyList()
      return when (val decoded = RemoteHidDecoder.decodeAacpFrame(packet, rawPacketIndex = rawPacketIndex)) {
        is RemoteHidDecodeResult.Success -> {
          val out = ArrayList<DispatchedRemoteHidReport>(decoded.subPackets.size)
          for (sub in decoded.subPackets) {
            when (sub.kind) {
              RemoteHidKind.HOST_OR_DEVICE_CONNECT -> {
                val info = RemoteHidDecoder.parseDeviceConnect(sub)
                if (info != null) {
                  val dev = registry.registerDeviceConnect(info, monotonicNs)
                  onLog(
                    "DeviceConnect: id=${dev.deviceId} (raw=${dev.rawDeviceId}, bit6=${dev.rawSideBit}) " +
                      "AccessoryService=${dev.accessoryService ?: dev.serviceName} " +
                      "loc=${dev.locationId} side=${dev.side.label} sideFlag=0x${dev.headerSideFlag.toString(16)} " +
                      "descLen=${dev.descriptorLength}B maxRpt=${dev.maxReportSize} fmt=${dev.descriptorFormat} " +
                      "seg=${dev.segmentId}"
                  )
                  if (dev.descriptorFormat.startsWith("UNKNOWN") ||
                    dev.descriptorFormat.startsWith("BPLIST00_ERROR") ||
                    dev.descriptorFormat.startsWith("XML_PLIST_EMPTY")
                  ) {
                    val note = "id=${dev.deviceId} fmt=${dev.descriptorFormat} hex=${dev.rawPayloadPreview}"
                    synchronized(firstTenLock) {
                      if (unrecognizedDescriptors.size >= 20) unrecognizedDescriptors.removeFirst()
                      unrecognizedDescriptors.addLast(note)
                    }
                    onLog("Unrecognized DeviceConnect descriptor preserved: $note")
                  }
                  if (_state.value != AapSessionState.STREAMING) {
                    setState(AapSessionState.SENSORS_READY)
                  }
                  publishDiagnosticsSnapshot()
                  if (registry.isAmbiguous(dev.deviceId, dev.headerSideFlag)) {
                    onLog("RemoteHID route collision: wire=${dev.deviceId} header=${dev.headerSideFlag}; physical identity unavailable")
                  } else if ((dev.isDevmotion6 || dev.isRawAccel || dev.isRawGyro) &&
                    registry.resolveActiveDevice(dev.deviceId, dev.headerSideFlag) === dev) {
                    onActivationRequested?.invoke(dev, "DeviceConnect ${dev.serviceName} (id=${dev.deviceId}, side=${dev.side.label})")
                  }
                }
              }

              RemoteHidKind.DEVICE_DISCONNECT -> {
                registry.unregisterDevice(sub.deviceId, sub.headerSideFlag)
                onLog("DeviceDisconnect: id=${sub.deviceId} (active association removed)")
                publishDiagnosticsSnapshot()
              }

              RemoteHidKind.DEVICE_CONFIRM_CONNECT -> {
                onLog("DeviceConfirmConnect: id=${sub.deviceId} sideFlag=0x${sub.headerSideFlag.toString(16)}")
                if (registry.resolveActiveDevice(sub.deviceId, sub.headerSideFlag) == null &&
                  !registry.isAmbiguous(sub.deviceId, sub.headerSideFlag)) {
                  onUnannouncedDeviceConfirm?.invoke((sub.headerSideFlag ushr 1) and 1)
                }
              }

              RemoteHidKind.SET_REPORT -> {
                val respHex = sub.payload.toHex()
                setReportResponseCounter.incrementAndGet()
                lastSetReportResponseHex = "dev=${sub.deviceId} sideFlag=0x${sub.headerSideFlag.toString(16)} isResp=${sub.isResponse} status=${sub.statusByte} rptId=${sub.reportId} payload=[$respHex]"
                lastSetReportStatusByte = sub.statusByte
                onLog(
                  "SetReport response: dev=${sub.deviceId} isResp=${sub.isResponse} " +
                    "hasStatus=${sub.hasStatus} status=${sub.statusByte} payload=$respHex"
                )
                publishDiagnosticsSnapshot()
              }

              RemoteHidKind.GET_REPORT -> {
                val respHex = sub.payload.toHex()
                val parsedInterval = extractGetReportIntervalUs(sub.payload)
                getReportResponseCounter.incrementAndGet()
                lastGetReportResponseHex = "dev=${sub.deviceId} isResp=${sub.isResponse} status=${sub.statusByte} rptId=${sub.reportId} payload=[$respHex]"
                if (parsedInterval != null) {
                  lastGetReportVerifiedIntervalUs = parsedInterval
                }
                onLog(
                  "GetReport response: dev=${sub.deviceId} isResp=${sub.isResponse} " +
                    "status=${sub.statusByte} parsedIntervalUs=$parsedInterval payload=$respHex"
                )
                publishDiagnosticsSnapshot()
              }

              RemoteHidKind.INPUT_REPORT -> {
                val seq = inputSeqCounter.incrementAndGet()
                totalInputReports.incrementAndGet()

                // Resolve earbud identity IMMUTABLY at reception time before dispatching downstream
                val resolved = EarbudIdentityResolver.resolveAtReception(registry, sub)
                val connSeg = registry.currentSegmentId()
                val sensorSeg = registry.currentSensorSegmentId()

                if (seq <= 10L) {
                  val hexStr = sub.payload.toHex()
                  synchronized(firstTenLock) {
                    if (firstTenReports.size < 10) {
                      firstTenReports += RawInputReportDiagnostic(
                        sequenceIndex = seq,
                        monotonicNs = monotonicNs,
                        rawPacketIndex = sub.rawPacketIndex,
                        subPacketIndex = sub.subPacketIndex,
                        deviceId = sub.deviceId,
                        rawDeviceId = sub.rawDeviceId,
                        rawSideBit = sub.rawSideBit,
                        headerSideFlag = sub.headerSideFlag,
                        sideLabel = resolved.side.label,
                        identitySource = resolved.source.label,
                        hasTimestamp = sub.hasTimestamp,
                        reportId = sub.reportId,
                        payloadLength = sub.payload.size,
                        payloadHex = hexStr,
                        outcome = "RECEIVED"
                      )
                    }
                  }
                  onLog(
                    "InputReport #$seq: pkt=#${sub.rawPacketIndex}.${sub.subPacketIndex} devId=${sub.deviceId} " +
                      "(raw=${sub.rawDeviceId}, bit6=${sub.rawSideBit}, sideFlag=0x${sub.headerSideFlag.toString(16)}) " +
                      "resolved=${resolved.side.label} (${resolved.source.name}) len=${sub.payload.size}B"
                  )
                }

                if (_state.value != AapSessionState.STREAMING) {
                  setState(AapSessionState.STREAMING)
                }

                out += DispatchedRemoteHidReport(
                  subPacket = sub,
                  activeDevice = resolved.activeDevice,
                  resolvedSide = resolved.side,
                  identitySource = resolved.source,
                  connectionSegmentId = connSeg,
                  sensorSegmentId = sensorSeg,
                  sensorId = resolved.sensorId,
                  arrivalMonotonicNs = monotonicNs,
                  wasReassembledFragment = frame.wasFragmented,
                  wasCoalescedFrame = frame.wasCoalesced
                )
              }

              else -> Unit
            }
          }
          out
        }

        is RemoteHidDecodeResult.Malformed -> {
          lifetimeDecoderErrorCounter.incrementAndGet()
          val errs = decoderErrorCounter.incrementAndGet()
          rejectedInputReports.incrementAndGet()
          val errMsg = "pkt=#$rawPacketIndex: ${decoded.reason} (rawLen=${decoded.rawLength})"
          synchronized(firstTenLock) {
            if (recentErrors.size >= 20) recentErrors.removeFirst()
            recentErrors.addLast(errMsg)
          }
          if (operatingMode == OperatingMode.DEEP_DIAGNOSTICS) {
            _decoderErrors.value = errs
            publishDiagnosticsSnapshot()
            onLog("RemoteHID decode error: $errMsg")
          }
          emptyList()
        }
      }
    }
    return emptyList()
  }

  private fun extractGetReportIntervalUs(payload: ByteArray): Int? {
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
