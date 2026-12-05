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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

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
  val rxInputReports: Long = 0L,
  val decodedSamples: Long = 0L,
  val meanRxHz: Double = 0.0,
  val counterMissingSamples: Long = 0L,
  val counterLossPercent: Double = 0.0,
  val hostMedianMs: Double = 0.0,
  val hostP95Ms: Double = 0.0,
  val hostP99Ms: Double = 0.0,
  val hostMaxMs: Double = 0.0,
  val queueOverflows: Long = 0L,
  val summary: String = "No benchmark run yet."
)

/**
 * Coordinates paired Bluetooth device discovery, AirPods 3 M0 Classic L2CAP connection,
 * bounded AACP frame reassembly, active-segment RemoteHID routing, OperatingMode control
 * (DEEP_DIAGNOSTICS vs SKI_ENDURANCE), and controlled dual-earbud/raw-IMU hardware experiments.
 */
class AirPodsConnectionManager(
  private val context: Context
) {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val commandMutex = Mutex()
  private val connectionMutex = Mutex()

  val pipelineMetrics = AcquisitionPipelineMetrics()

  private val _operatingMode = MutableStateFlow(OperatingMode.DEEP_DIAGNOSTICS)
  val operatingMode: StateFlow<OperatingMode> = _operatingMode.asStateFlow()

  private val _protocolLogs = MutableStateFlow<List<String>>(emptyList())
  val protocolLogs: StateFlow<List<String>> = _protocolLogs.asStateFlow()

  private val _packetMonitor = MutableStateFlow<List<PacketMonitorEntry>>(emptyList())
  val packetMonitor: StateFlow<List<PacketMonitorEntry>> = _packetMonitor.asStateFlow()

  private val _pairedDevices = MutableStateFlow<List<PairedDeviceInfo>>(emptyList())
  val pairedDevices: StateFlow<List<PairedDeviceInfo>> = _pairedDevices.asStateFlow()

  private val _selectedDevice = MutableStateFlow<PairedDeviceInfo?>(null)
  val selectedDevice: StateFlow<PairedDeviceInfo?> = _selectedDevice.asStateFlow()

  private val _reconnectionHistory = MutableStateFlow<List<String>>(emptyList())
  val reconnectionHistory: StateFlow<List<String>> = _reconnectionHistory.asStateFlow()

  private val _experimentSummary = MutableStateFlow("Idle")
  val experimentSummary: StateFlow<String> = _experimentSummary.asStateFlow()

  private val _benchmarkResult = MutableStateFlow(ThroughputBenchmarkResult())
  val benchmarkResult: StateFlow<ThroughputBenchmarkResult> = _benchmarkResult.asStateFlow()

  private val _pipelineSnapshot = MutableStateFlow(PipelineMetricsSnapshot())
  val pipelineSnapshot: StateFlow<PipelineMetricsSnapshot> = _pipelineSnapshot.asStateFlow()

  val deviceRegistry = RemoteHidDeviceRegistry()
  val aapSession = AapSession(deviceRegistry) { message ->
    if (_operatingMode.value == OperatingMode.DEEP_DIAGNOSTICS || !message.startsWith("InputReport")) {
      appendLog(message)
    }
  }
  val aapDiagnostics: StateFlow<AapDiagnosticsSnapshot> = aapSession.diagnosticsSnapshot

  private val transport: BluetoothTransport = ClassicL2capTransport(context) { appendLog(it) }
  val transportDiagnostics: StateFlow<TransportDiagnostics> = transport.diagnostics

  private val _dispatchedReports = MutableSharedFlow<DispatchedRemoteHidReport>(extraBufferCapacity = 1024)
  val dispatchedReports: SharedFlow<DispatchedRemoteHidReport> = _dispatchedReports.asSharedFlow()

  private val _rawPackets = MutableSharedFlow<TimestampedPacket>(extraBufferCapacity = 512)
  val rawPackets: SharedFlow<TimestampedPacket> = _rawPackets.asSharedFlow()

  /** Synchronous non-blocking hooks for SessionRecorder & DualSensorCoordinator (zero silent drops). */
  @Volatile var onRawPacketForRecorder: ((TimestampedPacket) -> Unit)? = null
  @Volatile var onReassembledFrameForRecorder: ((AacpFrameReassembler.ReassembledFrame) -> Unit)? = null
  @Volatile var onReportDispatched: ((DispatchedRemoteHidReport) -> Unit)? = null
  @Volatile var onStreamRequested: ((EarbudSide, String) -> Unit)? = null
  @Volatile var onStreamStopped: (() -> Unit)? = null

  private val packetDispatchLock = Any()

  internal fun <T> betweenPackets(action: () -> T): T = synchronized(packetDispatchLock, action)

  private val packetRing = ArrayDeque<PacketMonitorEntry>(300)
  private val packetRingLock = Any()
  private val logRing = ArrayDeque<String>(400)
  private val logRingLock = Any()
  private val logDirtyCounter = AtomicInteger(0)

  private var connectJob: Job? = null
  private var reconnectJob: Job? = null
  private var postHostConnectCheckJob: Job? = null
  private var benchmarkJob: Job? = null
  @Volatile private var autoReconnectEnabled = false
  @Volatile private var lastConnectedAddress: String? = null
  @Volatile var requestedStreamHz: Int = 100

  private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

  init {
    aapSession.onActivationRequested = { device, reason ->
      scope.launch {
        activateDevmotionDevice(device, requestedStreamHz, reason)
      }
    }

    aapSession.onReassembledFrame = { frame ->
      pipelineMetrics.stage3ReassembledAacpFrames.incrementAndGet()
      onReassembledFrameForRecorder?.invoke(frame)
    }

    // Single synchronous sequential reader callback: preserves arrival order & reception-time identity
    transport.onPacketCallback = { pkt ->
      betweenPackets {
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
          for (report in dispatched) {
            pipelineMetrics.stage4RemoteHidInputReports.incrementAndGet()
            onReportDispatched?.invoke(report)
            if (!_dispatchedReports.tryEmit(report)) {
              pipelineMetrics.uiTelemetryDrops.incrementAndGet()
            }
          }
        }
      }
    }

    // Periodic 1 Hz coherent diagnostic & pipeline metrics publisher
    scope.launch {
      while (isActive) {
        transport.syncPacketCounts()
        aapSession.publishDiagnosticsSnapshot()
        _pipelineSnapshot.value = pipelineMetrics.snapshot(SystemClock.elapsedRealtimeNanos())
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
      .sortedByDescending { it.isLikelyAirPods3 }
    _pairedDevices.value = list
    if (_selectedDevice.value == null) {
      _selectedDevice.value = list.firstOrNull { it.isLikelyAirPods3 } ?: list.firstOrNull()
    }
    appendLog("Enumerated ${list.size} bonded Bluetooth devices (${list.count { it.isLikelyAirPods3 }} likely AirPods 3).")
  }

  @SuppressLint("MissingPermission")
  private fun mapPairedDevice(device: BluetoothDevice): PairedDeviceInfo {
    val name = runCatching { device.name }.getOrNull() ?: "Unknown Device"
    val addr = device.address
    val uuids = runCatching { device.uuids?.map { it.uuid.toString() } }.getOrNull().orEmpty()
    val hasAppleAapUuid = uuids.any {
      it.contains("74ec2172-0bad-4d01-8f77-997b2be0722a", ignoreCase = true) ||
        it.contains("0000110b", ignoreCase = true)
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

  fun connectAndRunM0Diagnostic(enableAutoReconnect: Boolean = true) {
    val target = _selectedDevice.value ?: run {
      appendLog("No Bluetooth device selected for M0 diagnostic.")
      return
    }
    lastConnectedAddress = target.address
    autoReconnectEnabled = enableAutoReconnect
    reconnectJob?.cancel()
    reconnectJob = null
    connectJob?.cancel()
    postHostConnectCheckJob?.cancel()
    connectJob = scope.launch {
      val connected = connectionMutex.withLock {
        performSingleConnectAttempt(target)
      }
      if (!connected && autoReconnectEnabled && transportDiagnostics.value.blocker == TransportBlocker.IO_ERROR) {
        scheduleReconnect(target)
      }
    }
  }

  private suspend fun performSingleConnectAttempt(target: PairedDeviceInfo): Boolean {
    aapSession.reset()
    pipelineMetrics.resetAll(SystemClock.elapsedRealtimeNanos())
    val seg = deviceRegistry.startNewSegment()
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
    transport.send(AapProtocolConstants.OPCODE_HANDSHAKE, segId)
    appendLog("TX Handshake (${AapProtocolConstants.OPCODE_HANDSHAKE.size}B): ${AapProtocolConstants.OPCODE_HANDSHAKE.toCompactHex()}")
    delay(200)

    // Step 3: Byte-exact Feature flags 14B & Notifications
    aapSession.recordSetFeaturesSent(AapProtocolConstants.PACKET_SET_FEATURES)
    transport.send(AapProtocolConstants.PACKET_SET_FEATURES, segId)
    appendLog("TX SetFeatures (${AapProtocolConstants.PACKET_SET_FEATURES.size}B): ${AapProtocolConstants.PACKET_SET_FEATURES.toCompactHex()}")
    aapSession.setState(AapSessionState.FEATURES_ENABLED)
    delay(120)

    aapSession.recordEnableNotificationsSent(AapProtocolConstants.PACKET_ENABLE_NOTIFICATIONS)
    transport.send(AapProtocolConstants.PACKET_ENABLE_NOTIFICATIONS, segId)
    appendLog("TX EnableNotifications (${AapProtocolConstants.PACKET_ENABLE_NOTIFICATIONS.size}B): ${AapProtocolConstants.PACKET_ENABLE_NOTIFICATIONS.toCompactHex()}")
    aapSession.setState(AapSessionState.NOTIFICATIONS_ENABLED)
    delay(120)

    // Step 4: RemoteHID HostConnect descriptor 0x00000800
    val gen = aapSession.nextGeneration()
    val hostConnect = RemoteHidEncoder.encodeHostConnect(gen, sideBit = 0)
    aapSession.recordHostConnectSent(hostConnect, gen)
    transport.send(hostConnect, segId)
    aapSession.setState(AapSessionState.REMOTE_HID_HOST_CONNECTED)
    appendLog("TX RemoteHID HostConnect (${hostConnect.size}B, gen=$gen): ${hostConnect.toCompactHex()}")

    // Monitor post-HostConnect service enumeration after 1.5s
    postHostConnectCheckJob?.cancel()
    postHostConnectCheckJob = scope.launch {
      delay(1500)
      val services = deviceRegistry.activeDevices.value
      val names = services.map { it.accessoryService ?: it.serviceName }
      if (services.isEmpty()) {
        appendLog("DIAGNOSIS: 0 DeviceConnect services received 1.5s after HostConnect (rxMtu=${transportDiagnostics.value.negotiatedRxMtu}).")
      } else if (deviceRegistry.findDevmotion6Devices().isEmpty()) {
        val rawMotion = deviceRegistry.findRawAccelDevices() + deviceRegistry.findRawGyroDevices()
        if (rawMotion.isEmpty()) {
          appendLog("DIAGNOSIS: Only non-motion services announced ($names) — devmotion6 absent.")
        } else {
          appendLog("DIAGNOSIS: devmotion6 absent, raw accel/gyro present ($names). Auto-activating raw fallback...")
          startRawAccelGyroFallback(requestedStreamHz)
        }
      }
    }
    return true
  }

  private suspend fun activateDevmotionDevice(
    device: VirtualHidDevice,
    targetHz: Int,
    reason: String
  ): Boolean = commandMutex.withLock {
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
    requestedStreamHz = targetHz.coerceAtLeast(0)
    val devmotionDevices = deviceRegistry.findDevmotion6Devices()
    val targets = if (devmotionDevices.isNotEmpty()) {
      devmotionDevices
    } else {
      val fallback = VirtualHidDevice(
        deviceId = AapProtocolConstants.FALLBACK_DEVICE_ID_DEVMOTION6,
        rawDeviceId = AapProtocolConstants.FALLBACK_DEVICE_ID_DEVMOTION6,
        rawSideBit = 0,
        side = aapSession.primarySide.value,
        locationId = null,
        serviceName = "devmotion6_fallback",
        accessoryService = "devmotion6",
        product = null,
        vendorId = null,
        productId = null,
        maxReportSize = null,
        serialHash = null,
        headerSideFlag = 0,
        reportDescriptorBytes = ByteArray(0),
        parsedDescriptor = null,
        descriptorFormat = "FALLBACK",
        rawPayloadPreview = "",
        connectionSegmentId = deviceRegistry.currentSegmentId(),
        segmentId = deviceRegistry.currentSensorSegmentId(),
        announcedAtMonotonicNs = SystemClock.elapsedRealtimeNanos()
      )
      listOf(fallback)
    }
    var sent = 0
    for (dev in targets) {
      if (activateDevmotionDevice(dev, targetHz, "Start fused motion ${targetHz}Hz")) {
        sent++
      }
    }
    if (targetHz <= 0) onStreamStopped?.invoke()
    return if (sent > 0) Result.success(sent) else Result.failure(IllegalStateException("Transport not connected"))
  }

  suspend fun startRawAccelStream(targetHz: Int): Result<Int> =
    sendRawServiceInterval(deviceRegistry.findRawAccelDevices(), "accel", targetHz)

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
    targetHz: Int
  ): Result<Int> = commandMutex.withLock {
    if (targets.isEmpty()) {
      return@withLock Result.failure(IllegalStateException("No active $label RemoteHID services announced"))
    }
    val intervalUs = if (targetHz <= 0) 0 else (1_000_000 / targetHz)
    var sent = 0
    val segId = deviceRegistry.currentSegmentId()
    for (dev in targets) {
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
    commandMutex.withLock {
      val segId = deviceRegistry.currentSegmentId()
      val allActive = (deviceRegistry.findDevmotion6Devices() +
        deviceRegistry.findRawAccelDevices() +
        deviceRegistry.findRawGyroDevices()).distinctBy { it.deviceId }
      for (dev in allActive) {
        val gen = aapSession.nextGeneration()
        val pkt = RemoteHidEncoder.encodeSetReportInterval(
          deviceId = dev.deviceId,
          generationCounter = gen,
          intervalUs = 0,
          reportId = 1,
          reportType = 2,
          sideBit = (dev.headerSideFlag ushr 1) and 0x01
        )
        transport.send(pkt, segId)
        delay(50)
      }
    }
    onStreamStopped?.invoke()
    _experimentSummary.value = "Sent stop (0us) SetReport to active motion services."
    appendLog(_experimentSummary.value)
  }

  /**
   * Section 12 & 13: Controlled experiment targeting physical LEFT or RIGHT earbud via active
   * descriptors + bounded addressing probes (header sideBit 0 vs 1, wire bit-6 toggle).
   */
  suspend fun runSingleEarbudTest(targetSide: EarbudSide, targetHz: Int = requestedStreamHz) {
    val active = deviceRegistry.activeDevices.value.filter { it.isDevmotion6 || it.isRawAccel || it.isRawGyro }
    if (active.isEmpty()) {
      _experimentSummary.value = "Single-earbud test (${targetSide.label}): no active motion services."
      appendLog(_experimentSummary.value)
      return
    }
    val matching = active.filter { it.side == targetSide }
    if (matching.isNotEmpty()) {
      matching.filter { it.isDevmotion6 }.forEach { dev ->
        activateDevmotionDevice(dev, targetHz, "Test ${targetSide.label} devmotion6")
        delay(100)
      }
      sendRawServiceInterval(matching.filter { it.isRawAccel || it.isRawGyro }, "test_${targetSide.label}", targetHz)
      _experimentSummary.value = "Tested ${targetSide.label}: activated ${matching.size} announced active service(s)."
    } else {
      // Research probe: target rawDeviceId with candidate bit-6 (0x40) and header sideFlag (0 vs 2)
      val baseDev = active.firstOrNull { it.isDevmotion6 } ?: active.first()
      val candidateWireId = baseDev.rawDeviceId or 0x40
      val candidateSideBit = if (targetSide == EarbudSide.LEFT) 1 else 0
      val segId = deviceRegistry.currentSegmentId()
      val intervalUs = 1_000_000 / targetHz.coerceAtLeast(25)
      commandMutex.withLock {
        val gen1 = aapSession.nextGeneration()
        val p1 = RemoteHidEncoder.encodeSetReportInterval(baseDev.rawDeviceId, gen1, intervalUs, 1, 2, candidateSideBit)
        transport.send(p1, segId)
        appendLog("RESEARCH PROBE [${targetSide.label}] dev=${baseDev.rawDeviceId} sideBit=$candidateSideBit hex=${p1.toCompactHex()}")
        delay(150)

        val gen2 = aapSession.nextGeneration()
        val p2 = RemoteHidEncoder.encodeSetReportInterval(candidateWireId, gen2, intervalUs, 1, 2, candidateSideBit)
        transport.send(p2, segId)
        appendLog("RESEARCH PROBE [${targetSide.label}] bit6-set dev=$candidateWireId sideBit=$candidateSideBit hex=${p2.toCompactHex()}")
      }
      _experimentSummary.value = "Probed ${targetSide.label} addressing (primary is ${aapSession.primarySide.value.label}); check SetReport status & InputReport logs."
    }
  }

  /**
   * Section 12 & 13: Controlled bounded dual-earbud & simultaneous raw accel/gyro probe.
   * Logs every SetReport request and response status byte without altering identity resolution.
   */
  suspend fun runSimultaneousStreamsExperiment(targetHz: Int = 50) {
    val segId = deviceRegistry.currentSegmentId()
    val intervalUs = 1_000_000 / targetHz.coerceAtLeast(25)
    val motionDevs = deviceRegistry.activeDevices.value.filter { it.isDevmotion6 || it.isRawAccel || it.isRawGyro }
    if (motionDevs.isEmpty()) {
      _experimentSummary.value = "Simultaneous probe aborted: 0 motion services active."
      return
    }
    var txCount = 0
    commandMutex.withLock {
      // 1. Activate all announced motion services (devmotion6 + raw accel + raw gyro)
      for (dev in motionDevs) {
        val gen = aapSession.nextGeneration()
        val pkt = RemoteHidEncoder.encodeSetReportInterval(
          deviceId = dev.deviceId,
          generationCounter = gen,
          intervalUs = intervalUs,
          reportId = 1,
          reportType = 2,
          sideBit = (dev.headerSideFlag ushr 1) and 0x01
        )
        transport.send(pkt, segId)
        txCount++
        appendLog("SIMULTANEOUS ACTIVATE dev=${dev.deviceId} (${dev.accessoryService ?: dev.serviceName}, side=${dev.side.label}): ${pkt.toCompactHex()}")
        delay(120)
      }
      // 2. Bounded research probe: send raw accel/gyro SetReport with flipped sideBit & bit 6 (0x40)
      val accelRawId = deviceRegistry.findRawAccelDevices().firstOrNull()?.rawDeviceId ?: AapProtocolConstants.FALLBACK_DEVICE_ID_ACCEL
      val gyroRawId = deviceRegistry.findRawGyroDevices().firstOrNull()?.rawDeviceId ?: AapProtocolConstants.FALLBACK_DEVICE_ID_GYRO
      for (rawId in listOf(accelRawId, gyroRawId)) {
        for ((wireId, sb) in listOf((rawId or 0x40) to 0, (rawId or 0x40) to 1, rawId to 1)) {
          val gen = aapSession.nextGeneration()
          val pkt = RemoteHidEncoder.encodeSetReportInterval(wireId, gen, intervalUs, 1, 2, sb)
          transport.send(pkt, segId)
          txCount++
          appendLog("SIMULTANEOUS RESEARCH PROBE wireId=$wireId (raw=$rawId, bit6=${(wireId ushr 6) and 1}) sideBit=$sb: ${pkt.toCompactHex()}")
          delay(120)
        }
      }
    }
    _experimentSummary.value = "Simultaneous probe sent $txCount bounded requests @ ${targetHz}Hz. Check SetReport response statuses & InputReport streams."
    appendLog(_experimentSummary.value)
  }

  /**
   * Section 7 & 13: Measures actual throughput, loss, and latency over a controlled window
   * under the active OperatingMode (DEEP_DIAGNOSTICS vs SKI_ENDURANCE).
   */
  fun runThroughputBenchmark(durationSec: Int = 10, targetHz: Int = requestedStreamHz) {
    benchmarkJob?.cancel()
    benchmarkJob = scope.launch {
      val mode = _operatingMode.value
      val before = pipelineMetrics.snapshot(SystemClock.elapsedRealtimeNanos())
      _benchmarkResult.value = ThroughputBenchmarkResult(
        running = true,
        modeLabel = mode.label,
        targetHz = targetHz,
        durationSec = durationSec,
        summary = "Benchmark running (${durationSec}s in ${mode.name})..."
      )
      appendLog("Throughput benchmark STARTED (${durationSec}s, mode=${mode.name}, targetHz=$targetHz)")
      delay(durationSec * 1000L)
      val after = pipelineMetrics.snapshot(SystemClock.elapsedRealtimeNanos())
      val deltaRx = (after.stage4RemoteHidInputReports - before.stage4RemoteHidInputReports).coerceAtLeast(0L)
      val deltaDecoded = (after.stage5ValidDecodedSamples - before.stage5ValidDecodedSamples).coerceAtLeast(0L)
      val deltaMissing = (after.counterAnalysis.estimatedMissingCounterSamples - before.counterAnalysis.estimatedMissingCounterSamples).coerceAtLeast(0L)
      val deltaOverflows = (after.recorderQueueOverflows - before.recorderQueueOverflows).coerceAtLeast(0L)
      val meanHz = deltaRx.toDouble() / durationSec.toDouble()
      val totalExpected = (deltaRx + deltaMissing).coerceAtLeast(1L)
      val lossPct = deltaMissing * 100.0 / totalExpected
      val summary = String.format(
        Locale.US,
        "%s (%ds): %.2f Hz | rx=%d decoded=%d | counterMissing=%d (%.2f%%) | P95=%.1fms P99=%.1fms Max=%.1fms | qOvf=%d",
        mode.name, durationSec, meanHz, deltaRx, deltaDecoded, deltaMissing, lossPct,
        after.hostArrivalIntervals.p95Ms, after.hostArrivalIntervals.p99Ms, after.hostArrivalIntervals.maxMs, deltaOverflows
      )
      _benchmarkResult.value = ThroughputBenchmarkResult(
        running = false,
        completed = true,
        modeLabel = mode.label,
        targetHz = targetHz,
        durationSec = durationSec,
        rxInputReports = deltaRx,
        decodedSamples = deltaDecoded,
        meanRxHz = meanHz,
        counterMissingSamples = deltaMissing,
        counterLossPercent = lossPct,
        hostMedianMs = after.hostArrivalIntervals.medianMs,
        hostP95Ms = after.hostArrivalIntervals.p95Ms,
        hostP99Ms = after.hostArrivalIntervals.p99Ms,
        hostMaxMs = after.hostArrivalIntervals.maxMs,
        queueOverflows = deltaOverflows,
        summary = summary
      )
      appendLog("Throughput benchmark DONE: $summary")
      publishCoherentUiSnapshots()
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
        ExactDiagnosticStage.MTU_LIMITED_SERVICES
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
    if (snap.decodedPropagatedInputReports == 0L && snap.decodedUnchangedInputReports > 0L) {
      return ExactDiagnosticStage.DECODED_VALUES_UNCHANGED
    }
    return ExactDiagnosticStage.STREAMING_LIVE
  }

  fun disconnect() {
    autoReconnectEnabled = false
    reconnectJob?.cancel()
    reconnectJob = null
    connectJob?.cancel()
    connectJob = null
    postHostConnectCheckJob?.cancel()
    postHostConnectCheckJob = null
    benchmarkJob?.cancel()
    scope.launch {
      connectionMutex.withLock {
        runCatching { stopImuStream() }
        transport.disconnect()
        aapSession.reset()
        appendLog("Bluetooth transport disconnected.")
        publishCoherentUiSnapshots()
      }
    }
  }

  private fun scheduleReconnect(target: PairedDeviceInfo) {
    reconnectJob?.cancel()
    reconnectJob = scope.launch {
      val delays = listOf(2000L, 4000L, 8000L, 16000L)
      for ((attempt, delayMs) in delays.withIndex()) {
        pipelineMetrics.reconnectCount.incrementAndGet()
        val msg = "Reconnect attempt ${attempt + 1}/${delays.size} in ${delayMs / 1000}s for ${target.name}"
        _reconnectionHistory.value = (_reconnectionHistory.value + "${timeFormat.format(Date())} $msg").takeLast(50)
        appendLog(msg)
        delay(delayMs)
        if (!autoReconnectEnabled) return@launch
        val connected = connectionMutex.withLock {
          if (!autoReconnectEnabled) return@withLock false
          performSingleConnectAttempt(target)
        }
        if (connected) {
          _reconnectionHistory.value = (_reconnectionHistory.value + "${timeFormat.format(Date())} Reconnected").takeLast(50)
          return@launch
        }
        if (transportDiagnostics.value.blocker != TransportBlocker.IO_ERROR) {
          appendLog("Stopping auto-reconnect due to non-transient blocker: ${transportDiagnostics.value.blocker}")
          return@launch
        }
      }
    }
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
    val line = "[${timeFormat.format(Date())}] [${SystemClock.elapsedRealtimeNanos()}] $message"
    synchronized(logRingLock) {
      if (logRing.size >= 400) logRing.removeFirst()
      logRing.addLast(line)
    }
    logDirtyCounter.incrementAndGet()
  }

  private fun ByteArray.toCompactHex(): String = joinToString("") { "%02x".format(it) }
}
