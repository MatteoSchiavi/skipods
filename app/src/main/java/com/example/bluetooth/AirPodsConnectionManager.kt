package com.example.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.example.diagnostics.UsbDiagnostics
import com.example.protocol.AacpFrameReassembler
import com.example.protocol.AapDiagnosticsSnapshot
import com.example.protocol.AapProtocolConstants
import com.example.protocol.AapSession
import com.example.protocol.AapSessionState
import com.example.protocol.DispatchedRemoteHidReport
import com.example.protocol.EarbudSide
import com.example.protocol.ExactDiagnosticStage
import com.example.protocol.RemoteHidDeviceRegistry
import com.example.protocol.RemoteHidEncoder
import com.example.protocol.VirtualHidDevice
import com.example.sensors.AirPodsFusedSample
import com.example.sensors.AirPodsRawSample
import com.example.sensors.CircularIntervalTracker
import com.example.sensors.AcquisitionPipelineMetrics
import com.example.sensors.OperatingMode
import com.example.sensors.PipelineMetricsSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class PacketMonitorEntry(
  val index: Long,
  val monotonicNs: Long,
  val direction: PacketDirection,
  val segmentId: Int,
  val length: Int,
  val hexPreview: String,
  val fullHex: String,
  val summary: String
)

data class ThroughputBenchmarkResult(
  val running: Boolean = false,
  val completed: Boolean = false,
  val modeLabel: String = "",
  val targetHz: Int = 100,
  val durationSec: Int = 0,
  val decodedSamples: Long = 0L,
  val meanRxHz: Double = 0.0,
  val queueOverflows: Long = 0L,
  val summary: String = "No benchmark run yet."
)

/**
 * Coordinates paired Bluetooth device discovery, AirPods 3 M0 Classic L2CAP connection,
 * bounded AACP frame reassembly, active-segment RemoteHID routing, OperatingMode control
 * (DEEP_DIAGNOSTICS vs SKI_ENDURANCE), and controlled dual-earbud/raw-IMU hardware experiments.
 */
class AirPodsConnectionManager internal constructor(
  private val context: Context,
  private val transportFactory: (Int, AtomicLong, (String) -> Unit) -> BluetoothTransport = { link, indices, logger ->
    val transportId = if (link == 0) "android_classic_l2cap_0x1001" else "android_classic_l2cap_0x1001_second"
    ClassicL2capTransport(context, transportId, indices, logger)
  },
  private val link: Int = 0,
  private val packetDispatchLock: Any = Any(),
  private val packetIndices: AtomicLong = AtomicLong(),
  private val connectionSegments: AtomicInteger = AtomicInteger(1)
) {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val commandMutex = Mutex()
  private val connectionMutex = Mutex()
  private val dualProbeMutex = Mutex()

  val pipelineMetrics = AcquisitionPipelineMetrics()

  private val _operatingMode = MutableStateFlow(OperatingMode.SKI_ENDURANCE)
  val operatingMode: StateFlow<OperatingMode> = _operatingMode.asStateFlow()

  private val _protocolLogs = MutableStateFlow<List<String>>(emptyList())
  val protocolLogs: StateFlow<List<String>> = _protocolLogs.asStateFlow()

  private val _packetMonitor = MutableStateFlow<List<PacketMonitorEntry>>(emptyList())
  val packetMonitor: StateFlow<List<PacketMonitorEntry>> = _packetMonitor.asStateFlow()

  private val _pairedDevices = MutableStateFlow<List<PairedDeviceInfo>>(emptyList())
  val pairedDevices: StateFlow<List<PairedDeviceInfo>> = _pairedDevices.asStateFlow()

  private val _selectedDevice = MutableStateFlow<PairedDeviceInfo?>(null)
  val selectedDevice: StateFlow<PairedDeviceInfo?> = _selectedDevice.asStateFlow()
  private val _secondConnection = MutableStateFlow<AirPodsConnectionManager?>(null)
  val secondConnection: StateFlow<AirPodsConnectionManager?> = _secondConnection.asStateFlow()

  private val _reconnectionHistory = MutableStateFlow<List<String>>(emptyList())
  val reconnectionHistory: StateFlow<List<String>> = _reconnectionHistory.asStateFlow()
  private val adapterReadySignal = MutableStateFlow(0)

  private val _experimentSummary = MutableStateFlow("Idle")
  val experimentSummary: StateFlow<String> = _experimentSummary.asStateFlow()

  private val _benchmarkResult = MutableStateFlow(ThroughputBenchmarkResult())
  val benchmarkResult: StateFlow<ThroughputBenchmarkResult> = _benchmarkResult.asStateFlow()

  private val _pipelineSnapshot = MutableStateFlow(PipelineMetricsSnapshot())
  val pipelineSnapshot: StateFlow<PipelineMetricsSnapshot> = _pipelineSnapshot.asStateFlow()

  val deviceRegistry = RemoteHidDeviceRegistry(connectionSegments::incrementAndGet)
  val aapSession = AapSession(deviceRegistry) { message ->
    if (_operatingMode.value == OperatingMode.DEEP_DIAGNOSTICS || !message.startsWith("InputReport")) {
      appendLog(message)
    } else {
      UsbDiagnostics.record("protocol") { mapOf("message" to message) }
    }
  }
  val aapDiagnostics: StateFlow<AapDiagnosticsSnapshot> = aapSession.diagnosticsSnapshot

  private val transport: BluetoothTransport = transportFactory(link, packetIndices, ::appendLog)
  val transportDiagnostics: StateFlow<TransportDiagnostics> = transport.diagnostics
  private val _imuStreamStatus = MutableStateFlow(ImuStreamStatus.IDLE)
  val imuStreamStatus: StateFlow<ImuStreamStatus> = _imuStreamStatus.asStateFlow()

  private val _dispatchedReports = MutableSharedFlow<DispatchedRemoteHidReport>(extraBufferCapacity = 1024)
  val dispatchedReports: SharedFlow<DispatchedRemoteHidReport> = _dispatchedReports.asSharedFlow()

  private val _rawPackets = MutableSharedFlow<TimestampedPacket>(extraBufferCapacity = 512)
  val rawPackets: SharedFlow<TimestampedPacket> = _rawPackets.asSharedFlow()

  /** Synchronous non-blocking hooks for SessionRecorder & DualSensorCoordinator (zero silent drops). */
  @Volatile var onRawPacketForRecorder: ((TimestampedPacket) -> Unit)? = null
    set(value) {
      field = value
      _secondConnection.value?.onRawPacketForRecorder = value
    }
  @Volatile var onReassembledFrameForRecorder: ((AacpFrameReassembler.ReassembledFrame, Int) -> Unit)? = null
    set(value) {
      field = value
      _secondConnection.value?.onReassembledFrameForRecorder = value
    }
  internal val logPacketDetails: Boolean
    get() = _operatingMode.value == OperatingMode.DEEP_DIAGNOSTICS || onRawPacketForRecorder == null
  @Volatile var onReportDispatched: ((DispatchedRemoteHidReport) -> Unit)? = null
  @Volatile var onStreamRequested: ((EarbudSide, String) -> Unit)? = null
  @Volatile var onStreamStopped: (() -> Unit)? = null

  private val pendingRxChunks = ArrayDeque<TimestampedPacket>()
  private val imuRecovery = ImuRecovery()
  private val fusedArrivals = mutableMapOf<EarbudSide, AirPodsFusedSample>()
  private val rawAccelerometers = mutableMapOf<EarbudSide, AirPodsRawSample>()
  private val rawGyroscopes = mutableMapOf<EarbudSide, AirPodsRawSample>()
  private var confirmReplySegment = -1
  private var confirmReplyRoutes = 0
  private var reopenedForImuOutage = false
  private var initializedImuConnection = -1
  @Volatile private var lastMotionNs = 0L
  private var benchmarkSamples: MutableMap<String, CircularIntervalTracker>? = null

  internal fun <T> betweenPackets(action: () -> T): T = synchronized(packetDispatchLock, action)
  internal fun capturePreroll(): List<TimestampedPacket> = betweenPackets {
    (pendingRxChunks + _secondConnection.value?.pendingRxChunks.orEmpty()).sortedBy { it.packetIndex }
  }
  internal fun pendingReassemblyBytes(): Int =
    aapSession.frameReassembler.pendingBytes() +
      (_secondConnection.value?.aapSession?.frameReassembler?.pendingBytes() ?: 0)

  private val isConnected: Boolean get() = transportDiagnostics.value.state == TransportConnectionState.CONNECTED
  internal fun hasConnectedAirPods(): Boolean = isConnected || _secondConnection.value?.isConnected == true
  internal fun connectedMotionDevices(): List<VirtualHidDevice> =
    deviceRegistry.activeDevices.value.takeIf { isConnected }.orEmpty() +
      _secondConnection.value?.connectedMotionDevices().orEmpty()

  internal fun connectionForSegment(id: Int): AirPodsConnectionManager? =
    if (deviceRegistry.currentSegmentId() == id) this
    else _secondConnection.value?.takeIf { it.deviceRegistry.currentSegmentId() == id }

  internal fun hasActiveSensorSegment(connection: Int, sensorSegment: Int): Boolean =
    connectionForSegment(connection)?.let { it.isConnected && it.deviceRegistry.currentSensorSegmentId() == sensorSegment } == true

  internal fun hasIndependentPairSelection(): Boolean =
    reconnectTarget != null && _secondConnection.value?.reconnectTarget != null

  internal fun batteryPercentFor(side: EarbudSide): Int? {
    val source = if (hasIndependentPairSelection()) {
      listOfNotNull(this, _secondConnection.value).firstOrNull {
        it.isConnected && it.aapSession.primarySide.value == side
      } ?: return null
    } else this
    val battery = source.aapSession.battery.value ?: return null
    return when (side) {
      EarbudSide.LEFT -> battery.leftPercent
      EarbudSide.RIGHT -> battery.rightPercent
      EarbudSide.UNKNOWN -> null
    }?.takeIf { it in 1..100 }
  }

  internal fun freshRawMotion(side: EarbudSide, now: Long, freshness: Long, after: Long = 0): AirPodsRawSample? =
    betweenPackets {
      val accel = rawAccelerometers[side]
      val gyro = rawGyroscopes[side]
      if (accel != null && gyro != null && accel.sensorId == gyro.sensorId &&
        accel.connectionSegmentId == gyro.connectionSegmentId && accel.segmentId == gyro.segmentId &&
        isConnected && deviceRegistry.currentSegmentId() == gyro.connectionSegmentId &&
        deviceRegistry.currentSensorSegmentId() == gyro.segmentId &&
        accel.hostMonotonicNs >= after && gyro.hostMonotonicNs >= after &&
        now - accel.hostMonotonicNs in 0..freshness && now - gyro.hostMonotonicNs in 0..freshness) gyro
      else _secondConnection.value?.freshRawMotion(side, now, freshness, after)
    }

  private val packetRing = ArrayDeque<PacketMonitorEntry>(300)
  private val packetRingLock = Any()
  private val logRing = ArrayDeque<String>(400)
  private val logRingLock = Any()
  private val logDirtyCounter = AtomicInteger(0)

  @Volatile private var connectJob: Job? = null
  @Volatile private var reconnectJob: Job? = null
  private var benchmarkJob: Job? = null
  @Volatile private var autoReconnectEnabled = false
  @Volatile private var reconnectTarget: PairedDeviceInfo? = null
  @Volatile private var autoMotionEnabled = true
  @Volatile private var recordingRawEnabled = false
  @Volatile var requestedStreamHz: Int = 100

  private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

  init {
    aapSession.operatingMode = _operatingMode.value
    aapSession.onActivationRequested = { device, reason ->
      scope.launch {
        if (device.isDevmotion6) {
          if (autoMotionEnabled) activateDevmotionDevice(device, requestedStreamHz, reason)
        } else if (recordingRawEnabled && autoMotionEnabled) {
          sendRawServiceInterval(listOf(device), "recording", requestedStreamHz, automatic = true)
        }
      }
    }
    aapSession.onUnannouncedDeviceConfirm = { route ->
      val sensorSegment = deviceRegistry.currentSensorSegmentId()
      val connection = deviceRegistry.currentSegmentId()
      if (confirmReplySegment != sensorSegment) {
        confirmReplySegment = sensorSegment
        confirmReplyRoutes = 0
      }
      val mask = 1 shl route
      if (confirmReplyRoutes and mask == 0) {
        confirmReplyRoutes = confirmReplyRoutes or mask
        scope.launch {
          sendHostConnect(connection, "RemoteHID confirm", sideBit = route, requiredSensorSegment = sensorSegment)
        }
      }
    }

    aapSession.onReassembledFrame = { frame ->
      pipelineMetrics.stage3ReassembledAacpFrames.incrementAndGet()
      if (logPacketDetails || frame.wasFragmented || frame.wasCoalesced) {
        UsbDiagnostics.record("aacp_frame") { mapOf(
          "first_packet" to frame.firstPacketIndex, "last_packet" to frame.lastPacketIndex,
          "bytes" to frame.bytes.size, "fragmented" to frame.wasFragmented, "coalesced" to frame.wasCoalesced
        ) }
      }
      onReassembledFrameForRecorder?.invoke(frame, deviceRegistry.currentSegmentId())
    }

    // Single synchronous sequential reader callback: preserves arrival order & reception-time identity
    transport.onPacketCallback = { pkt ->
      betweenPackets {
        val currentSegment = pkt.segmentId == deviceRegistry.currentSegmentId()
        val detailed = logPacketDetails
        if (detailed || !currentSegment || pkt.direction == PacketDirection.TX) {
          UsbDiagnostics.record("bluetooth_packet") { mapOf(
            "packet_index" to pkt.packetIndex, "direction" to pkt.direction.name, "transport_id" to pkt.transportId,
            "packet_monotonic_ns" to pkt.monotonicNs, "connection_segment" to pkt.segmentId,
            "current_segment" to currentSegment, "payload_base64" to pkt.payload
          ) }
        }
        if (!currentSegment) return@betweenPackets
        onRawPacketForRecorder?.invoke(pkt)

        if (!_rawPackets.tryEmit(pkt)) {
          if (_operatingMode.value == OperatingMode.DEEP_DIAGNOSTICS) {
            pipelineMetrics.uiTelemetryDrops.incrementAndGet()
          }
        }

        if (_operatingMode.value == OperatingMode.DEEP_DIAGNOSTICS) {
          recordPacketDiagnosticOnly(pkt)
        }

        if (pkt.direction == PacketDirection.RX) {
          pipelineMetrics.stage1RawSocketReads.incrementAndGet()
          pipelineMetrics.stage2RawBytesReceived.addAndGet(pkt.payload.size.toLong())

          val dispatched = aapSession.handleIncomingChunk(pkt.payload, pkt.monotonicNs, pkt.packetIndex)
          val pending = aapSession.frameReassembler.pendingPacketIndices()
          pendingRxChunks.removeAll { it.packetIndex !in pending }
          if (pkt.packetIndex in pending) {
            if (pendingRxChunks.size == 128) pendingRxChunks.removeFirst()
            pendingRxChunks.addLast(pkt)
          }
          for (report in dispatched) {
            pipelineMetrics.stage4RemoteHidInputReports.incrementAndGet()
            if (detailed || report.resolvedSide == EarbudSide.UNKNOWN) UsbDiagnostics.record("remote_hid_report") {
              val sub = report.subPacket
              mapOf(
                "packet_index" to sub.rawPacketIndex, "sub_packet_index" to sub.subPacketIndex,
                "kind" to sub.kind.name, "wire_device_id" to sub.deviceId, "status" to sub.statusByte,
                "report_id" to sub.reportId, "generation" to sub.generationCounter,
                "sensor_id" to report.sensorId, "side" to report.resolvedSide.name,
                "identity_source" to report.identitySource.name, "connection_segment" to report.connectionSegmentId,
                "sensor_segment" to report.sensorSegmentId, "device_timestamp_raw" to sub.deviceTimestampRaw
              )
            }
            onReportDispatched?.invoke(report)
            if (!_dispatchedReports.tryEmit(report)) {
              pipelineMetrics.uiTelemetryDrops.incrementAndGet()
            }
          }
        }
      }
    }

    scope.launch {
      transportDiagnostics.collect { diagnostics ->
        UsbDiagnostics.record("transport_state") { mapOf(
          "transport_id" to transport.transportId, "state" to diagnostics.state.name, "blocker" to diagnostics.blocker.name,
          "rx_mtu" to diagnostics.negotiatedRxMtu, "tx_mtu" to diagnostics.negotiatedTxMtu,
          "error" to diagnostics.lastErrorMessage
        ) }
        if (diagnostics.state == TransportConnectionState.ERROR && diagnostics.blocker == TransportBlocker.IO_ERROR &&
          autoReconnectEnabled && connectJob?.isActive != true) {
          reconnectTarget?.let(::scheduleReconnect)
        }
      }
    }

    // Periodic 1 Hz coherent diagnostic & pipeline metrics publisher
    scope.launch {
      while (isActive) {
        refreshImuStream()
        transport.syncPacketCounts()
        aapSession.publishDiagnosticsSnapshot()
        val snapshot = pipelineMetrics.snapshot(SystemClock.elapsedRealtimeNanos())
        _pipelineSnapshot.value = snapshot
        UsbDiagnostics.record("pipeline") { mapOf(
          "mode" to _operatingMode.value.name, "connection_segment" to deviceRegistry.currentSegmentId(),
          "raw_reads" to snapshot.stage1RawSocketReads, "raw_bytes" to snapshot.stage2RawBytesReceived,
          "frames" to snapshot.stage3ReassembledAacpFrames, "reports" to snapshot.stage4RemoteHidInputReports,
          "decoded" to snapshot.stage5ValidDecodedSamples, "dispatched" to snapshot.stage6SamplesDispatched,
          "accepted" to snapshot.stage7SamplesAcceptedByRecorderQueue, "written" to snapshot.stage8SamplesWrittenToStorage,
          "recorder_overflows" to snapshot.recorderQueueOverflows, "parser_errors" to snapshot.parserErrors,
          "duplicates" to snapshot.duplicateReports, "stale" to snapshot.staleEvents,
          "reconnects" to snapshot.reconnectCount, "host_hz" to snapshot.hostArrivalIntervals.actualHz,
          "device_hz" to snapshot.deviceTimestampIntervals.actualHz
        ) }
        if (_operatingMode.value == OperatingMode.DEEP_DIAGNOSTICS) {
          synchronized(packetRingLock) {
            _packetMonitor.value = packetRing.toList()
          }
        }
        if (logDirtyCounter.getAndSet(0) > 0) {
          synchronized(logRingLock) {
            _protocolLogs.value = logRing.toList()
          }
        }
        delay(1000L)
      }
    }
  }

  fun setOperatingMode(mode: OperatingMode) {
    _operatingMode.value = mode
    aapSession.operatingMode = mode
    if (mode == OperatingMode.SKI_ENDURANCE) {
      appendLog("OperatingMode -> SKI_ENDURANCE (zero per-packet hex/UI churn; lossless binary active)")
    } else {
      appendLog("OperatingMode -> DEEP_DIAGNOSTICS (full packet inspection enabled)")
    }
    publishCoherentUiSnapshots()
    _secondConnection.value?.setOperatingMode(mode)
  }

  fun publishCoherentUiSnapshots() {
    transport.syncPacketCounts()
    aapSession.publishDiagnosticsSnapshot()
    _pipelineSnapshot.value = pipelineMetrics.snapshot(SystemClock.elapsedRealtimeNanos())
    synchronized(packetRingLock) {
      _packetMonitor.value = packetRing.toList()
    }
    synchronized(logRingLock) {
      _protocolLogs.value = logRing.toList()
    }
  }

  fun hasBluetoothPermissions(): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      ContextCompat.checkSelfPermission(context, android.Manifest.permission.BLUETOOTH_CONNECT) ==
        PackageManager.PERMISSION_GRANTED
    } else {
      ContextCompat.checkSelfPermission(context, android.Manifest.permission.BLUETOOTH) ==
        PackageManager.PERMISSION_GRANTED
    }
  }

  @SuppressLint("MissingPermission")
  fun refreshPairedDevices() {
    if (!hasBluetoothPermissions()) {
      appendLog("Cannot enumerate paired devices: BLUETOOTH_CONNECT permission not granted.")
      _pairedDevices.value = emptyList()
      return
    }
    val adapter: BluetoothAdapter? =
      (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
    if (adapter == null) {
      appendLog("BluetoothAdapter unavailable on this device.")
      _pairedDevices.value = emptyList()
      return
    }
    val bonded = runCatching { adapter.bondedDevices }.getOrNull().orEmpty()
    val list = bonded.map { dev -> mapPairedDevice(dev) }
      .sortedWith(compareByDescending<PairedDeviceInfo> { it.name.contains("AirPods", ignoreCase = true) }
        .thenByDescending { it.isLikelyAirPods3 }.thenBy { it.name }.thenBy { it.address })
    _pairedDevices.value = list
    val selectedAddress = _selectedDevice.value?.address
    _selectedDevice.value = list.firstOrNull { it.address == selectedAddress }
      ?: list.firstOrNull { it.isLikelyAirPods3 }
    appendLog("Enumerated ${list.size} bonded Bluetooth devices (${list.count { it.isLikelyAirPods3 }} likely AirPods 3).")
  }

  @SuppressLint("MissingPermission")
  private fun mapPairedDevice(device: BluetoothDevice): PairedDeviceInfo {
    val name = runCatching { device.name }.getOrNull() ?: "Unknown Device"
    val addr = device.address
    val uuids = runCatching { device.uuids?.map { it.uuid.toString() } }.getOrNull().orEmpty()
    val hasAppleAapUuid = uuids.any {
      it.equals(AapProtocolConstants.APPLE_AAP_SERVICE_UUID, ignoreCase = true)
    }
    val nameLower = name.lowercase(Locale.US)
    val isAirPods = nameLower.contains("airpods")
    val reason = when {
      nameLower.contains("airpods 3") || nameLower.contains("airpods (3") -> "Name matches AirPods 3"
      isAirPods && hasAppleAapUuid -> "AirPods name + Apple AAP UUID"
      isAirPods -> "AirPods name match (check Product ID 0x2013 over AAP)"
      hasAppleAapUuid -> "Apple AAP UUID detected"
      else -> "Standard bonded device"
    }
    val parts = addr.split(":")
    val masked = if (parts.size == 6) "${parts[0]}:${parts[1]}:XX:XX:${parts[4]}:${parts[5]}" else "XX:XX"
    return PairedDeviceInfo(
      name = name,
      address = addr,
      maskedAddress = masked,
      bondState = device.bondState,
      deviceType = device.type,
      uuids = uuids,
      isLikelyAirPods3 = isAirPods || hasAppleAapUuid,
      detectionReason = reason
    )
  }

  fun selectDevice(device: PairedDeviceInfo) {
    _selectedDevice.value = device
    appendLog("Selected target device: ${device.name} (${device.maskedAddress})")
  }

  fun isCurrentBluetoothTarget(device: PairedDeviceInfo?): Boolean =
    device != null && reconnectTarget?.address == device.address

  @Synchronized
  internal fun connectSecondPair(device: PairedDeviceInfo): Boolean {
    val primaryAddress = reconnectTarget?.address ?: _selectedDevice.value?.address
    if (link != 0 || primaryAddress == null || device.address == primaryAddress || !device.isLikelyAirPods3) return false
    val other = betweenPackets {
      _secondConnection.value ?: AirPodsConnectionManager(
        context, transportFactory, 1, packetDispatchLock, packetIndices, connectionSegments
      ).also { manager ->
        manager.onRawPacketForRecorder = onRawPacketForRecorder
        manager.onReassembledFrameForRecorder = onReassembledFrameForRecorder
        manager.onReportDispatched = { report -> onReportDispatched?.invoke(report) }
        manager.requestedStreamHz = requestedStreamHz
        manager.setOperatingMode(_operatingMode.value)
        _secondConnection.value = manager
      }
    }
    other.selectDevice(device)
    other.connectAndRunM0Diagnostic()
    return true
  }

  @Synchronized
  fun connectAndRunM0Diagnostic(enableAutoReconnect: Boolean = true) {
    val target = _selectedDevice.value ?: run {
      appendLog("No Bluetooth device selected for M0 diagnostic.")
      return
    }
    if (_secondConnection.value?.isCurrentBluetoothTarget(target) == true) {
      appendLog("Scegli un indirizzo Bluetooth diverso per la prima coppia.")
      return
    }
    if (reconnectTarget?.address == target.address &&
      (connectJob?.isActive == true || transportDiagnostics.value.state == TransportConnectionState.CONNECTED)) {
      appendLog("Connect ignored for the current target; the Bluetooth connection is already open or opening.")
      return
    }
    reconnectTarget = target
    autoMotionEnabled = true
    autoReconnectEnabled = enableAutoReconnect
    reconnectJob?.cancel()
    reconnectJob = null
    connectJob?.cancel()
    connectJob = scope.launch {
      val connected = connectionMutex.withLock {
        performSingleConnectAttempt(target)
      }
      if ((!connected || transportDiagnostics.value.state == TransportConnectionState.ERROR) &&
        autoReconnectEnabled && canRetryConnection()) {
        scheduleReconnect(target)
      }
    }
  }

  private suspend fun performSingleConnectAttempt(target: PairedDeviceInfo, isReconnect: Boolean = false): Boolean {
    val seg = betweenPackets {
      pendingRxChunks.clear()
      aapSession.reset()
      imuRecovery.reset()
      fusedArrivals.clear()
      rawAccelerometers.clear()
      rawGyroscopes.clear()
      if (!isReconnect) reopenedForImuOutage = false
      initializedImuConnection = -1
      publishImuStatus(ImuStreamStatus.IDLE)
      val reconnectCount = if (isReconnect) pipelineMetrics.reconnectCount.get() + 1 else 0L
      pipelineMetrics.resetAll(SystemClock.elapsedRealtimeNanos())
      pipelineMetrics.reconnectCount.set(reconnectCount)
      deviceRegistry.startNewSegment()
    }
    aapSession.setState(AapSessionState.TRANSPORT_CONNECTING)
    appendLog("=== M0 Diagnostic Start (segment=$seg) -> ${target.name} (${target.maskedAddress}) ===")

    val connResult = transport.connect(target.address, seg)
    if (connResult.isFailure) {
      aapSession.setState(AapSessionState.BLOCKED)
      appendLog("M0 halted at Classic L2CAP socket open: ${transportDiagnostics.value.blocker} — ${connResult.exceptionOrNull()?.message}")
      return false
    }

    aapSession.setState(AapSessionState.SOCKET_OPEN)
    val segId = deviceRegistry.currentSegmentId()

    // Step 2: Byte-exact AAP Handshake (00000400010002000000000000000000)
    aapSession.setState(AapSessionState.HANDSHAKE_SENT)
    aapSession.recordHandshakeSent(AapProtocolConstants.OPCODE_HANDSHAKE)
    if (transport.send(AapProtocolConstants.OPCODE_HANDSHAKE, segId).isFailure) return false
    appendLog("TX Handshake (${AapProtocolConstants.OPCODE_HANDSHAKE.size}B): ${AapProtocolConstants.OPCODE_HANDSHAKE.toCompactHex()}")
    delay(200)

    // Step 3: Byte-exact Feature flags 14B & Notifications
    aapSession.recordSetFeaturesSent(AapProtocolConstants.PACKET_SET_FEATURES)
    if (transport.send(AapProtocolConstants.PACKET_SET_FEATURES, segId).isFailure) return false
    appendLog("TX SetFeatures (${AapProtocolConstants.PACKET_SET_FEATURES.size}B): ${AapProtocolConstants.PACKET_SET_FEATURES.toCompactHex()}")
    aapSession.setState(AapSessionState.FEATURES_ENABLED)
    delay(120)

    aapSession.recordEnableNotificationsSent(AapProtocolConstants.PACKET_ENABLE_NOTIFICATIONS)
    if (transport.send(AapProtocolConstants.PACKET_ENABLE_NOTIFICATIONS, segId).isFailure) return false
    appendLog("TX EnableNotifications (${AapProtocolConstants.PACKET_ENABLE_NOTIFICATIONS.size}B): ${AapProtocolConstants.PACKET_ENABLE_NOTIFICATIONS.toCompactHex()}")
    aapSession.setState(AapSessionState.NOTIFICATIONS_ENABLED)
    delay(120)

    if (!sendHostConnect(segId, "initialization")) return false
    betweenPackets {
      initializedImuConnection = segId
      imuRecovery.arm(deviceRegistry.currentSensorSegmentId(), SystemClock.elapsedRealtimeNanos())
      if (aapSession.state.value.ordinal < AapSessionState.REMOTE_HID_HOST_CONNECTED.ordinal) {
        aapSession.setState(AapSessionState.REMOTE_HID_HOST_CONNECTED)
      }
    }
    return transportDiagnostics.value.state == TransportConnectionState.CONNECTED
  }

  private suspend fun sendHostConnect(
    connection: Int,
    reason: String,
    recoverySegment: Int? = null,
    sideBit: Int = 0,
    requiredSensorSegment: Int? = null
  ): Boolean =
    commandMutex.withLock {
      if (connection != deviceRegistry.currentSegmentId() ||
        transportDiagnostics.value.state != TransportConnectionState.CONNECTED) return@withLock false
      if (requiredSensorSegment != null &&
        requiredSensorSegment != deviceRegistry.currentSensorSegmentId()) return@withLock false
      if (recoverySegment != null && !shouldSendImuRecovery(connection, recoverySegment)) return@withLock false
      val generation = aapSession.nextGeneration()
      val packet = RemoteHidEncoder.encodeHostConnect(generation, sideBit)
      val sent = transport.send(packet, connection).isSuccess
      if (sent) aapSession.recordHostConnectSent(packet, generation)
      appendLog("TX RemoteHID HostConnect ($reason, gen=$generation, sideBit=$sideBit): sent=$sent hex=${packet.toCompactHex()}")
      sent
    }

  fun retryImuStream() {
    scope.launch { refreshImuStream(manual = true) }
  }

  private suspend fun refreshImuStream(manual: Boolean = false) {
    var stalled: Pair<Int, Int>? = null
    val recovery = betweenPackets {
      val connection = deviceRegistry.currentSegmentId()
      if (transportDiagnostics.value.state != TransportConnectionState.CONNECTED ||
        initializedImuConnection != connection) {
        publishImuStatus(ImuStreamStatus.IDLE)
        return@betweenPackets null
      }
      if (!autoMotionEnabled) {
        publishImuStatus(ImuStreamStatus.PAUSED)
        return@betweenPackets null
      }
      val segment = deviceRegistry.currentSensorSegmentId()
      val now = SystemClock.elapsedRealtimeNanos()
      imuRecovery.arm(segment, now)
      val startRecovery = imuRecovery.startRecovery(now, manual)
      val status = imuRecovery.status(now, hasService = motionEndpoints().any { it.isDevmotion6 || recordingRawEnabled })
      publishImuStatus(status)
      if (status == ImuStreamStatus.UNAVAILABLE && !reopenedForImuOutage &&
        (reconnectTarget?.isLikelyAirPods3 == true || aapSession.primarySide.value != EarbudSide.UNKNOWN)) {
        stalled = connection to segment
      }
      if (startRecovery) connection to segment else null
    }
    stalled?.let { epoch -> reconnectTarget?.let { scheduleReconnect(it, stalledImu = epoch) } }
    if (recovery == null) return

    val (connection, segment) = recovery
    if (!shouldSendImuRecovery(connection, segment)) return
    val targets = motionEndpoints().filter {
      it.connectionSegmentId == connection && it.segmentId == segment && (it.isDevmotion6 || recordingRawEnabled)
    }
    if (targets.isEmpty()) {
      sendHostConnect(connection, "IMU service recovery", recoverySegment = segment)
    } else {
      for (device in targets.filter { it.isDevmotion6 }) {
        activateDevmotionDevice(device, requestedStreamHz, "IMU stream recovery", duringRecovery = true)
      }
      if (recordingRawEnabled && shouldSendImuRecovery(connection, segment)) {
        sendRawServiceInterval(targets.filter { it.isRawAccel || it.isRawGyro },
          "recording recovery", requestedStreamHz, automatic = true)
      }
    }
  }

  private fun motionEndpoints(): List<VirtualHidDevice> = deviceRegistry.activeDevices.value.filter {
    it.isDevmotion6 || it.isRawAccel || it.isRawGyro
  }

  private fun claimStalledImuReconnect(connection: Int, sensorSegment: Int): Boolean = betweenPackets {
    if (reopenedForImuOutage || !autoMotionEnabled || initializedImuConnection != connection ||
      transportDiagnostics.value.state != TransportConnectionState.CONNECTED ||
      deviceRegistry.currentSensorSegmentId() != sensorSegment ||
      imuRecovery.status(SystemClock.elapsedRealtimeNanos(), hasService = false) != ImuStreamStatus.UNAVAILABLE) {
      return@betweenPackets false
    }
    reopenedForImuOutage = true
    true
  }

  private fun shouldSendImuRecovery(connection: Int, segment: Int): Boolean = betweenPackets {
    autoMotionEnabled && initializedImuConnection == connection &&
      deviceRegistry.currentSegmentId() == connection && deviceRegistry.currentSensorSegmentId() == segment &&
      transportDiagnostics.value.state == TransportConnectionState.CONNECTED &&
      imuRecovery.status(SystemClock.elapsedRealtimeNanos(), hasService = false) == ImuStreamStatus.RECOVERING
  }

  private fun publishImuStatus(status: ImuStreamStatus) {
    if (_imuStreamStatus.value == status) return
    _imuStreamStatus.value = status
    val connection = deviceRegistry.currentSegmentId()
    val segment = deviceRegistry.currentSensorSegmentId()
    appendLog("IMU stream -> ${status.name} (connSeg=$connection, sensorSeg=$segment)")
    UsbDiagnostics.record("imu_stream_state") {
      mapOf("state" to status.name, "connection_segment" to connection, "sensor_segment" to segment)
    }
  }

  private fun canRetryConnection(): Boolean = transportDiagnostics.value.blocker.let {
    it == TransportBlocker.IO_ERROR || it == TransportBlocker.NONE || it == TransportBlocker.BLUETOOTH_DISABLED
  }

  internal fun onBluetoothAdapterPoweredOn() {
    adapterReadySignal.update { it + 1 }
    _secondConnection.value?.onBluetoothAdapterPoweredOn()
  }

  private suspend fun activateDevmotionDevice(
    device: VirtualHidDevice,
    targetHz: Int,
    reason: String,
    duringRecovery: Boolean = false
  ): Boolean = commandMutex.withLock {
    if (device.connectionSegmentId != deviceRegistry.currentSegmentId() ||
      device.segmentId != deviceRegistry.currentSensorSegmentId() ||
      deviceRegistry.resolveActiveDevice(device.deviceId, device.headerSideFlag) !== device ||
      (targetHz > 0 && !autoMotionEnabled) ||
      (duringRecovery && !shouldSendImuRecovery(device.connectionSegmentId, device.segmentId))) {
      return@withLock false
    }
    val intervalUs = if (targetHz <= 0) 0 else (1_000_000 / targetHz)
    val segId = deviceRegistry.currentSegmentId()
    val sideBit = (device.headerSideFlag ushr 1) and 0x01
    val gen = aapSession.nextGeneration()
    val setReportPkt = RemoteHidEncoder.encodeSetReportInterval(
      deviceId = device.deviceId,
      generationCounter = gen,
      intervalUs = intervalUs,
      reportId = 1,
      reportType = 2,
      sideBit = sideBit
    )
    aapSession.recordSetReportSent(
      targetDescription = "${device.accessoryService ?: device.serviceName} devId=${device.deviceId} side=${device.side.label} gen=$gen sideBit=$sideBit interval=${intervalUs}us ($reason)",
      bytes = setReportPkt
    )
    if (intervalUs > 0) {
      onStreamRequested?.invoke(device.side, reason)
    }
    val sent = transport.send(setReportPkt, segId).isSuccess
    appendLog(
      "SetReport ($reason): devId=${device.deviceId} gen=$gen sideBit=$sideBit " +
        "interval=${intervalUs}us sent=$sent hex=${setReportPkt.toCompactHex()}"
    )
    if (!sent) return@withLock false

    if (intervalUs > 0) {
      delay(120)
      val getGen = aapSession.nextGeneration()
      val getReportPkt = RemoteHidEncoder.encodeGetReport(
        deviceId = device.deviceId,
        generationCounter = getGen,
        reportId = 1,
        reportType = 2,
        sideBit = sideBit
      )
      aapSession.recordGetReportSent(getReportPkt)
      val getSent = transport.send(getReportPkt, segId).isSuccess
      appendLog("TX GetReport feature=1 verification (devId=${device.deviceId}, gen=$getGen): sent=$getSent hex=${getReportPkt.toCompactHex()}")
    }
    true
  }

  suspend fun startImuStream(targetHz: Int): Result<Int> {
    require(targetHz in 0..200)
    if (targetHz == 0) {
      stopImuStream()
      return Result.success(0)
    }
    betweenPackets {
      if (!autoMotionEnabled) imuRecovery.reset()
      requestedStreamHz = targetHz
      autoMotionEnabled = true
    }
    val targets = deviceRegistry.findDevmotion6Devices()
    if (targets.isEmpty()) {
      refreshImuStream(manual = true)
      return Result.failure(IllegalStateException("In attesa del servizio inerziale AirPods"))
    }
    var sent = 0
    for (dev in targets) {
      if (activateDevmotionDevice(dev, targetHz, "Start fused motion ${targetHz}Hz")) {
        sent++
      }
    }
    return if (sent > 0) Result.success(sent) else Result.failure(IllegalStateException("Transport not connected"))
  }

  suspend fun startRawAccelStream(targetHz: Int): Result<Int> =
    sendRawServiceInterval(deviceRegistry.findRawAccelDevices(), "accel", targetHz)

  suspend fun applyRecordingImuRate(targetHz: Int, includeRaw: Boolean) {
    val updateFused = targetHz != requestedStreamHz || !autoMotionEnabled || imuStreamStatus.value != ImuStreamStatus.LIVE
    requestedStreamHz = targetHz
    recordingRawEnabled = includeRaw
    if (updateFused) {
      val result = startImuStream(targetHz)
      if (transportDiagnostics.value.state == TransportConnectionState.CONNECTED && result.isFailure) {
        appendLog("Recording IMU target ${targetHz}Hz pending: ${result.exceptionOrNull()?.message}")
      }
    }
    if (!isConnected && connectJob?.isActive != true && canRetryConnection()) {
      reconnectTarget?.let { scheduleReconnect(it) }
    }
    if (includeRaw) {
      sendRawServiceInterval(
        deviceRegistry.findRawAccelDevices() + deviceRegistry.findRawGyroDevices(),
        "recording", targetHz, automatic = true
      )
    }
    _secondConnection.value?.applyRecordingImuRate(targetHz, includeRaw)
  }

  suspend fun finishRecordingRaw() {
    _secondConnection.value?.finishRecordingRaw()
    if (!recordingRawEnabled) return
    recordingRawEnabled = false
    sendRawServiceInterval(
      deviceRegistry.findRawAccelDevices() + deviceRegistry.findRawGyroDevices(),
      "recording stopped", 0
    )
  }

  suspend fun startRawGyroStream(targetHz: Int): Result<Int> =
    sendRawServiceInterval(deviceRegistry.findRawGyroDevices(), "gyro", targetHz)

  suspend fun startRawAccelGyroFallback(targetHz: Int): Result<Int> =
    sendRawServiceInterval(
      deviceRegistry.findRawAccelDevices() + deviceRegistry.findRawGyroDevices(),
      "accel+gyro",
      targetHz
    )

  private suspend fun sendRawServiceInterval(
    targets: List<VirtualHidDevice>,
    label: String,
    targetHz: Int,
    automatic: Boolean = false
  ): Result<Int> = commandMutex.withLock {
    if (targets.isEmpty()) {
      return@withLock Result.failure(IllegalStateException("No active $label RemoteHID services announced"))
    }
    val intervalUs = if (targetHz <= 0) 0 else (1_000_000 / targetHz)
    var sent = 0
    val segId = deviceRegistry.currentSegmentId()
    for (dev in targets) {
      if (automatic && (!recordingRawEnabled || !autoMotionEnabled || targetHz != requestedStreamHz)) break
      if (dev.connectionSegmentId != segId ||
        deviceRegistry.resolveActiveDevice(dev.deviceId, dev.headerSideFlag) !== dev) continue
      val sideBit = (dev.headerSideFlag ushr 1) and 0x01
      val gen = aapSession.nextGeneration()
      val pkt = RemoteHidEncoder.encodeSetReportInterval(
        deviceId = dev.deviceId,
        generationCounter = gen,
        intervalUs = intervalUs,
        reportId = 1,
        reportType = 2,
        sideBit = sideBit
      )
      aapSession.recordSetReportSent("RAW $label ${dev.serviceName} devId=${dev.deviceId}", pkt)
      if (intervalUs > 0) onStreamRequested?.invoke(dev.side, "Raw $label ${targetHz}Hz")
      if (transport.send(pkt, segId).isSuccess) {
        sent++
        appendLog("TX Raw $label SetReport (devId=${dev.deviceId}, side=${dev.side.label}, interval=${intervalUs}us): ${pkt.toCompactHex()}")
      }
      delay(80)
    }
    if (sent > 0) Result.success(sent) else Result.failure(IllegalStateException("Transport write failed"))
  }

  suspend fun stopImuStream() {
    stopLocalImuStream()
    _secondConnection.value?.stopImuStream()
  }

  private suspend fun stopLocalImuStream() {
    betweenPackets {
      autoMotionEnabled = false
      imuRecovery.reset()
    }
    var sent = 0
    commandMutex.withLock {
      val segId = deviceRegistry.currentSegmentId()
      val allActive = (deviceRegistry.findDevmotion6Devices() +
        deviceRegistry.findRawAccelDevices() +
        deviceRegistry.findRawGyroDevices())
      for (dev in allActive) {
        if (dev.connectionSegmentId != segId ||
          deviceRegistry.resolveActiveDevice(dev.deviceId, dev.headerSideFlag) !== dev) continue
        val gen = aapSession.nextGeneration()
        val pkt = RemoteHidEncoder.encodeSetReportInterval(
          deviceId = dev.deviceId,
          generationCounter = gen,
          intervalUs = 0,
          reportId = 1,
          reportType = 2,
          sideBit = (dev.headerSideFlag ushr 1) and 0x01
        )
        if (transport.send(pkt, segId).isSuccess) sent++
        delay(50)
      }
    }
    onStreamStopped?.invoke()
    _experimentSummary.value = "Stop (0us): commands sent to $sent motion services."
    appendLog(_experimentSummary.value)
  }

  /** Tests the requested earbud only when its own descriptor has been announced. */
  suspend fun runSingleEarbudTest(targetSide: EarbudSide, targetHz: Int = requestedStreamHz) {
    val active = deviceRegistry.activeDevices.value.filter { it.isDevmotion6 || it.isRawAccel || it.isRawGyro }
    if (active.isEmpty()) {
      _experimentSummary.value = "Single-earbud test (${targetSide.label}): no active motion services."
      appendLog(_experimentSummary.value)
      return
    }
    val matching = active.filter { it.side == targetSide }
    if (matching.isNotEmpty()) {
      betweenPackets {
        if (!autoMotionEnabled) imuRecovery.reset()
        autoMotionEnabled = true
      }
      var sent = 0
      matching.filter { it.isDevmotion6 }.forEach { dev ->
        if (activateDevmotionDevice(dev, targetHz, "Test ${targetSide.label} devmotion6")) sent++
        delay(100)
      }
      val raw = matching.filter { it.isRawAccel || it.isRawGyro }
      if (raw.isNotEmpty()) sent += sendRawServiceInterval(raw, "test_${targetSide.label}", targetHz).getOrDefault(0)
      _experimentSummary.value = "Test ${targetSide.label}: commands sent to $sent/${matching.size} motion services."
      appendLog(_experimentSummary.value)
    } else {
      _experimentSummary.value = "Servizio ${targetSide.label.lowercase(Locale.ROOT)} assente. Per provare questo lato, riponi l’altro AirPod nella custodia."
      appendLog(_experimentSummary.value)
    }
  }

  /** Requests discovery on the other RemoteHID route, then configures only announced fused endpoints. */
  suspend fun runSimultaneousStreamsExperiment(targetHz: Int = 50) {
    require(targetHz in 1..200)
    if (!dualProbeMutex.tryLock()) return
    try {
      val (connection, segment) = betweenPackets {
        deviceRegistry.currentSegmentId() to deviceRegistry.currentSensorSegmentId()
      }
      fun endpoints() = motionEndpoints().filter {
        it.side != EarbudSide.UNKNOWN && it.connectionSegmentId == connection && it.segmentId == segment
      }
      fun measurableSides(devices: List<VirtualHidDevice>) = devices.groupBy { it.side }.filterValues { sameSide ->
        sameSide.any { it.isDevmotion6 } || (sameSide.any { it.isRawAccel } && sameSide.any { it.isRawGyro })
      }
      val initial = endpoints()
      if (initial.isEmpty() || transportDiagnostics.value.state != TransportConnectionState.CONNECTED) {
        _experimentSummary.value = "Prova doppio IMU: attendi che almeno un AirPod trasmetta."
        return
      }
      _experimentSummary.value = "Prova doppio IMU: ricerca del secondo servizio in corso."
      if (measurableSides(initial).size < 2) {
        val routeBit = ((initial.first().headerSideFlag ushr 1) and 1) xor 1
        if (!sendHostConnect(connection, "dual discovery", sideBit = routeBit, requiredSensorSegment = segment)) {
          _experimentSummary.value = "Prova doppio IMU: richiesta al secondo servizio non inviata."
          return
        }
        delay(4_000L)
      }
      if (deviceRegistry.currentSegmentId() != connection || deviceRegistry.currentSensorSegmentId() != segment) {
        _experimentSummary.value = "Il primario o la connessione è cambiato durante la prova doppia."
        return
      }
      val found = measurableSides(endpoints())
      if (found.size < 2) {
        val sides = found.keys.joinToString(", ") { it.label.lowercase(Locale.ROOT) }
        _experimentSummary.value = if (sides.isEmpty()) {
          "Nessun servizio inerziale annunciato."
        } else {
          "Servizio disponibile per il solo lato $sides. Puoi registrare con questo AirPod."
        }
        UsbDiagnostics.record("dual_stream_probe") {
          mapOf("connection_segment" to connection, "sensor_segment" to segment,
            "announced_sides" to sides, "outcome" to "independent_endpoints_missing")
        }
      } else {
        val requestedAt = SystemClock.elapsedRealtimeNanos()
        val sent = requestDualImuStreams(connection, segment, found, targetHz)
        if (sent) delay(1500L)
        val sides = measuredFusedSides(connection, segment, requestedAt).toMutableSet()
        val now = SystemClock.elapsedRealtimeNanos()
        for (side in found.keys) {
          if (freshRawMotion(side, now, 750_000_000L, requestedAt) != null) sides.add(side)
        }
        _experimentSummary.value = if (sent) {
          if (sides.size == 2) {
            "Campioni ricevuti da entrambi. Muovi un AirPod alla volta, poi premi Verify Dual."
          } else {
            "Due servizi annunciati. Lati con campioni recenti: ${sides.joinToString { it.label }.ifEmpty { "nessuno" }}."
          }
        } else {
          "Prova doppio IMU: comando incompleto o servizio cambiato durante l’avvio."
        }
        UsbDiagnostics.record("dual_stream_probe") {
          mapOf("connection_segment" to connection, "sensor_segment" to segment,
            "left_received" to (EarbudSide.LEFT in sides), "right_received" to (EarbudSide.RIGHT in sides))
        }
      }
    } finally {
      appendLog(_experimentSummary.value)
      dualProbeMutex.unlock()
    }
  }

  private fun measuredFusedSides(connection: Int, segment: Int, requestedAt: Long): Set<EarbudSide> = betweenPackets {
    val now = SystemClock.elapsedRealtimeNanos()
    fusedArrivals.values.filter { sample ->
      sample.connectionSegmentId == connection && sample.segmentId == segment &&
        sample.hostMonotonicNs >= requestedAt && now - sample.hostMonotonicNs in 0..750_000_000L &&
        deviceRegistry.resolveActiveDevice(sample.wireDeviceId, sample.headerSideFlag)?.side == sample.earbudSide
    }.mapTo(mutableSetOf()) { it.earbudSide }
  }

  private suspend fun requestDualImuStreams(
    connection: Int, segment: Int, endpoints: Map<EarbudSide, List<VirtualHidDevice>>, targetHz: Int
  ): Boolean {
    val ready = betweenPackets {
      if (deviceRegistry.currentSegmentId() != connection ||
        deviceRegistry.currentSensorSegmentId() != segment) return@betweenPackets false
      requestedStreamHz = targetHz
      if (!autoMotionEnabled) imuRecovery.reset()
      autoMotionEnabled = true
      true
    }
    if (!ready) return false
    var started = 0
    for (devices in endpoints.values) {
      val fused = devices.firstOrNull { it.isDevmotion6 }
      val sent = if (fused != null) {
        activateDevmotionDevice(fused, targetHz, "Dual devmotion6")
      } else {
        sendRawServiceInterval(devices, "dual raw", targetHz).getOrDefault(0) == devices.size
      }
      if (sent) started++
    }
    return started == 2
  }

  internal fun observeMotion(arrivalNs: Long, fused: AirPodsFusedSample? = null) {
    lastMotionNs = arrivalNs
    if (fused != null) {
      val key = "${fused.earbudSide.label}/${fused.sensorId}/${fused.connectionSegmentId}:${fused.segmentId}"
      benchmarkSamples?.getOrPut(key) { CircularIntervalTracker(24_000) }
        ?.record(arrivalNs)
    }
  }

  internal fun observeFusedStream(sample: AirPodsFusedSample) {
    if (autoMotionEnabled && sample.earbudSide != EarbudSide.UNKNOWN) {
      imuRecovery.observe(sample.segmentId, sample.hostMonotonicNs)
      reopenedForImuOutage = false
      if ((sample.sensorTimestampNs ?: 0L) > 0) fusedArrivals[sample.earbudSide] = sample
    }
  }

  internal fun observeRawStream(sample: AirPodsRawSample) {
    val side = sample.earbudSide
    if (side == EarbudSide.UNKNOWN || sample.sensorTimestampNs == null) return
    val samples = if (sample.streamKind == "accel") rawAccelerometers else rawGyroscopes
    samples[side] = sample
    if (autoMotionEnabled && recordingRawEnabled &&
      freshRawMotion(side, sample.hostMonotonicNs, 500_000_000L) != null) {
      imuRecovery.observe(sample.segmentId, sample.hostMonotonicNs)
      reopenedForImuOutage = false
    }
  }

  fun runThroughputBenchmark(durationSec: Int = 60, targetHz: Int = requestedStreamHz) {
    if (benchmarkJob?.isActive == true) return
    require(durationSec in 1..120 && targetHz in 1..200)
    val mode = _operatingMode.value
    val inProgress = ThroughputBenchmarkResult(
      running = true, modeLabel = mode.label, targetHz = targetHz, durationSec = durationSec,
      summary = "Preparazione prova fused a $targetHz Hz"
    )
    _benchmarkResult.value = inProgress
    benchmarkJob = scope.launch {
      try {
        stopLocalImuStream()
        val stopRequested = SystemClock.elapsedRealtimeNanos()
        val drained = withTimeoutOrNull(10_000L) {
          while (SystemClock.elapsedRealtimeNanos() - maxOf(stopRequested, lastMotionNs) < 1_000_000_000L) {
            delay(250L)
          }
          true
        } == true
        check(drained) { "Persistono stream di movimento dopo il comando di stop" }
        startImuStream(targetHz).getOrThrow()
        delay(2000)
        val segment = deviceRegistry.currentSegmentId()
        val sensorSegment = deviceRegistry.currentSensorSegmentId()
        val streams = linkedMapOf<String, CircularIntervalTracker>()
        val start = betweenPackets {
          benchmarkSamples = streams
          SystemClock.elapsedRealtimeNanos()
        }
        val overflowBefore = pipelineMetrics.recorderQueueOverflows.get()
        delay(durationSec * 1000L)
        val elapsed = betweenPackets {
          benchmarkSamples = null
          (SystemClock.elapsedRealtimeNanos() - start) / 1e9
        }
        check(deviceRegistry.currentSegmentId() == segment && deviceRegistry.currentSensorSegmentId() == sensorSegment &&
          transportDiagnostics.value.state == TransportConnectionState.CONNECTED) { "Connessione cambiata durante la prova" }
        check(streams.isNotEmpty()) { "Nessun campione fused ricevuto nella finestra di misura" }
        val stats = streams.mapValues { it.value.snapshotInterval() }
        val total = stats.values.sumOf { it.count }
        val details = stats.entries.joinToString("\n") { (source, samples) ->
          String.format(Locale.US, "%s: %d campioni, %.1f Hz, %.1f%% target, p95 %.1f ms, max %.1f ms",
            source, samples.count, samples.count / elapsed, 100.0 * samples.count / (elapsed * targetHz),
            samples.p95Ms, samples.maxMs)
        }
        _benchmarkResult.value = inProgress.copy(
          running = false, completed = true, decodedSamples = total, meanRxHz = total / elapsed,
          queueOverflows = (pipelineMetrics.recorderQueueOverflows.get() - overflowBefore).coerceAtLeast(0),
          summary = "Fused $targetHz Hz · $durationSec s\n$details"
        )
      } catch (cancelled: kotlinx.coroutines.CancellationException) {
        _benchmarkResult.value = inProgress.copy(running = false, summary = "Prova interrotta")
        throw cancelled
      } catch (error: Exception) {
        _benchmarkResult.value = inProgress.copy(running = false, summary = error.message.orEmpty())
      } finally {
        betweenPackets { benchmarkSamples = null }
        appendLog(_benchmarkResult.value.summary)
      }
    }
  }

  fun diagnoseExactFailureStage(): ExactDiagnosticStage {
    val td = transportDiagnostics.value
    val aap = aapSession.state.value
    val snap = aapDiagnostics.value
    val devices = deviceRegistry.activeDevices.value

    if (td.state == TransportConnectionState.DISCONNECTED) return ExactDiagnosticStage.NOT_CONNECTED
    if (td.state == TransportConnectionState.BLOCKED || td.state == TransportConnectionState.ERROR) {
      return if (td.blocker == TransportBlocker.MTU_TOO_SMALL) {
        ExactDiagnosticStage.MTU_INSUFFICIENT
      } else {
        ExactDiagnosticStage.SOCKET_BLOCKED
      }
    }
    if ((td.negotiatedRxMtu ?: 0) in 1 until AapProtocolConstants.REQUIRED_RECEIVE_MTU) {
      return ExactDiagnosticStage.MTU_INSUFFICIENT
    }
    if (aap.ordinal < AapSessionState.REMOTE_HID_HOST_CONNECTED.ordinal) {
      return ExactDiagnosticStage.AACP_INIT_PENDING
    }
    if (devices.isEmpty()) {
      return ExactDiagnosticStage.AWAITING_DEVICE_CONNECT
    }
    if (deviceRegistry.findDevmotion6Devices().isEmpty()) {
      return if (deviceRegistry.findRawAccelDevices().isNotEmpty() || deviceRegistry.findRawGyroDevices().isNotEmpty()) {
        ExactDiagnosticStage.DEVMOTION6_ABSENT_RAW_ONLY
      } else {
        ExactDiagnosticStage.MOTION_SERVICE_ABSENT
      }
    }
    if (snap.lastSetReportTxHex == null) {
      return ExactDiagnosticStage.SET_REPORT_PENDING
    }
    if (snap.totalInputReportsReceived == 0L) {
      return ExactDiagnosticStage.NO_INPUT_REPORTS
    }
    if (snap.decodedPropagatedInputReports == 0L && snap.decodedUnchangedInputReports == 0L && snap.rejectedInputReports > 0L) {
      return ExactDiagnosticStage.INPUT_REPORTS_REJECTED
    }
    if (_imuStreamStatus.value != ImuStreamStatus.LIVE) return ExactDiagnosticStage.STREAM_STALE
    if (snap.decodedPropagatedInputReports == 0L && snap.decodedUnchangedInputReports > 0L) {
      return ExactDiagnosticStage.DECODED_VALUES_UNCHANGED
    }
    return ExactDiagnosticStage.STREAMING_LIVE
  }

  @Synchronized
  fun disconnect() {
    autoReconnectEnabled = false
    reconnectJob?.cancel()
    reconnectJob = null
    connectJob?.cancel()
    connectJob = null
    benchmarkJob?.cancel()
    scope.launch {
      connectionMutex.withLock {
        runCatching { stopLocalImuStream() }
        transport.disconnect()
        betweenPackets {
          pendingRxChunks.clear()
          aapSession.reset()
          imuRecovery.reset()
          initializedImuConnection = -1
          if (connectJob?.isActive != true) reconnectTarget = null
          publishImuStatus(ImuStreamStatus.IDLE)
        }
        appendLog("Bluetooth transport disconnected.")
        publishCoherentUiSnapshots()
      }
    }
  }

  @Synchronized
  private fun scheduleReconnect(target: PairedDeviceInfo, stalledImu: Pair<Int, Int>? = null) {
    if (!isAutoReconnectTarget(target) || reconnectJob?.isActive == true) return
    reconnectJob = scope.launch {
      val delays = listOf(2000L, 4000L, 8000L, 16000L)
      var attempt = 0
      var pendingStall = stalledImu
      while (attempt < delays.size && isAutoReconnectTarget(target)) {
        if (transportDiagnostics.value.blocker == TransportBlocker.BLUETOOTH_DISABLED) {
          appendLog("Auto-reconnect pending: waiting for the Bluetooth adapter")
          if (!waitForBluetoothAdapter(target)) return@launch
        }
        val delayMs = delays[attempt]
        val reason = if (pendingStall != null) "IMU unavailable" else "transport recovery"
        val msg = "Reconnect attempt ${attempt + 1}/${delays.size} in ${delayMs / 1000}s for ${target.name} ($reason)"
        _reconnectionHistory.value = (_reconnectionHistory.value + "${formatLocalTime()} $msg").takeLast(50)
        appendLog(msg)
        delay(delayMs)
        val connected = connectionMutex.withLock {
          if (!isAutoReconnectTarget(target)) return@withLock null
          pendingStall?.let { (connection, sensor) ->
            if (!claimStalledImuReconnect(connection, sensor)) return@withLock null
          }
          pendingStall = null
          performSingleConnectAttempt(target, isReconnect = true)
        } ?: return@launch
        if (connected && transportDiagnostics.value.state == TransportConnectionState.CONNECTED) {
          _reconnectionHistory.value = (_reconnectionHistory.value + "${formatLocalTime()} Bluetooth reconnected; awaiting IMU").takeLast(50)
          return@launch
        }
        if (!canRetryConnection()) {
          appendLog("Stopping auto-reconnect due to non-transient blocker: ${transportDiagnostics.value.blocker}")
          return@launch
        }
        if (transportDiagnostics.value.blocker != TransportBlocker.BLUETOOTH_DISABLED) attempt++
      }
    }
  }

  private fun isAutoReconnectTarget(target: PairedDeviceInfo): Boolean =
    autoReconnectEnabled && reconnectTarget?.address == target.address

  private suspend fun waitForBluetoothAdapter(target: PairedDeviceInfo): Boolean {
    while (isAutoReconnectTarget(target) && hasBluetoothPermissions()) {
      val signal = adapterReadySignal.value
      if (transport.isAdapterEnabled) return true
      withTimeoutOrNull(30_000L) { adapterReadySignal.first { it != signal } }
    }
    return false
  }

  private fun recordPacketDiagnosticOnly(pkt: TimestampedPacket) {
    val fullHex = pkt.payload.toCompactHex()
    val preview = pkt.payload.take(24).joinToString(" ") { "%02X".format(it) } +
      if (pkt.payload.size > 24) " …(+${pkt.payload.size - 24}B)" else ""
    val summary = when {
      pkt.payload.size >= 6 && pkt.payload[4] == 0x17.toByte() -> "RTBuddy/RemoteHID (${pkt.payload.size}B)"
      pkt.payload.size >= 6 && pkt.payload[4] == 0x04.toByte() -> "AAP Battery (${pkt.payload.size}B)"
      pkt.payload.size >= 6 && pkt.payload[4] == 0x4D.toByte() -> "AAP SetFeatures (${pkt.payload.size}B)"
      pkt.payload.size >= 6 && pkt.payload[4] == 0x0F.toByte() -> "AAP EnableNotifications (${pkt.payload.size}B)"
      pkt.payload.size >= 4 && pkt.payload[0] == 0x01.toByte() -> "AAP Handshake ACK (${pkt.payload.size}B)"
      pkt.payload.size >= 4 && pkt.payload[0] == 0x00.toByte() -> "AAP Handshake (${pkt.payload.size}B)"
      else -> "AAP Frame (${pkt.payload.size}B)"
    }
    val entry = PacketMonitorEntry(
      index = pkt.packetIndex,
      monotonicNs = pkt.monotonicNs,
      direction = pkt.direction,
      segmentId = pkt.segmentId,
      length = pkt.payload.size,
      hexPreview = "${pkt.direction.name}: $preview",
      fullHex = fullHex,
      summary = summary
    )
    synchronized(packetRingLock) {
      if (packetRing.size >= 300) packetRing.removeLast()
      packetRing.addFirst(entry)
    }
  }

  fun appendLog(message: String) {
    UsbDiagnostics.record("protocol") { mapOf("message" to message) }
    val line = "[${formatLocalTime()}] [${SystemClock.elapsedRealtimeNanos()}] $message"
    synchronized(logRingLock) {
      if (logRing.size >= 400) logRing.removeFirst()
      logRing.addLast(line)
    }
    logDirtyCounter.incrementAndGet()
  }

  private fun formatLocalTime(): String = synchronized(timeFormat) { timeFormat.format(Date()) }

  private fun ByteArray.toCompactHex(): String = joinToString("") { "%02x".format(it) }
}
