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
import com.example.protocol.AapDiagnosticsSnapshot
import com.example.protocol.AapProtocolConstants
import com.example.protocol.AapSession
import com.example.protocol.AapSessionState
import com.example.protocol.ExactDiagnosticStage
import com.example.protocol.RemoteHidDeviceRegistry
import com.example.protocol.RemoteHidEncoder
import com.example.protocol.RemoteHidSubPacket
import com.example.protocol.VirtualHidDevice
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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

/**
 * Coordinates paired Bluetooth device discovery, AirPods 3 detection, M0 L2CAP/AAP/RemoteHID
 * compatibility testing, automatic devmotion6 activation + GetReport verification, and reconnection.
 */
class AirPodsConnectionManager(
  private val context: Context
) {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val commandMutex = Mutex()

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

  val deviceRegistry = RemoteHidDeviceRegistry()
  val aapSession = AapSession(deviceRegistry) { appendLog(it) }
  val aapDiagnostics: StateFlow<AapDiagnosticsSnapshot> = aapSession.diagnosticsSnapshot

  private val transport: BluetoothTransport = ClassicL2capTransport(context) { appendLog(it) }
  val transportDiagnostics: StateFlow<TransportDiagnostics> = transport.diagnostics

  private val _subPackets = MutableSharedFlow<Pair<RemoteHidSubPacket, Long>>(extraBufferCapacity = 256)
  val subPackets: SharedFlow<Pair<RemoteHidSubPacket, Long>> = _subPackets.asSharedFlow()

  private val _rawPackets = MutableSharedFlow<TimestampedPacket>(extraBufferCapacity = 256)
  val rawPackets: SharedFlow<TimestampedPacket> = _rawPackets.asSharedFlow()

  private val connectionMutex = Mutex()
  private var connectJob: Job? = null
  private var reconnectJob: Job? = null
  private var postHostConnectCheckJob: Job? = null
  @Volatile
  private var autoReconnectEnabled = false
  @Volatile
  private var lastConnectedAddress: String? = null

  @Volatile
  var requestedStreamHz: Int = 100

  private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

  init {
    aapSession.onActivationRequested = { device, reason ->
      scope.launch {
        activateDevmotionDevice(device, requestedStreamHz, reason)
      }
    }

    scope.launch {
      transport.incomingPackets.collect { pkt ->
        recordPacket(pkt, "RX")
        _rawPackets.emit(pkt)
        val subs = aapSession.handleIncomingPacket(pkt.payload, pkt.monotonicNs)
        for (sub in subs) {
          _subPackets.emit(sub to pkt.monotonicNs)
        }
      }
    }
    scope.launch {
      transport.outgoingPackets.collect { pkt ->
        recordPacket(pkt, "TX")
        _rawPackets.emit(pkt)
      }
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

    // Step 3: Byte-exact Feature flags 14B (040004004d00d700000000000000) & Notifications (040004000f00ffffffff)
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

    // Monitor post-HostConnect service enumeration after 1.5s to diagnose MTU / missing devmotion6
    postHostConnectCheckJob?.cancel()
    postHostConnectCheckJob = scope.launch {
      delay(1500)
      val services = deviceRegistry.devices.value
      val names = services.map { it.accessoryService ?: it.serviceName }
      if (services.isEmpty()) {
        appendLog("DIAGNOSIS: 0 DeviceConnect services received 1.5s after HostConnect (rxMtu=${transportDiagnostics.value.negotiatedRxMtu}).")
      } else if (deviceRegistry.findDevmotion6Devices().isEmpty()) {
        val rawMotion = deviceRegistry.findRawAccelDevices() + deviceRegistry.findRawGyroDevices()
        if (rawMotion.isEmpty()) {
          appendLog("DIAGNOSIS: Only non-motion services announced ($names) — matches 672B MTU limitation behavior (devmotion6 absent).")
        } else {
          appendLog("DIAGNOSIS: devmotion6 absent, but raw accel/gyro present ($names). Auto-activating raw accel/gyro fallback...")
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
    val sent = transport.send(setReportPkt, segId).isSuccess
    appendLog(
      "Auto SetReport ($reason): devId=${device.deviceId} gen=$gen sideBit=$sideBit " +
        "interval=${intervalUs}us sent=$sent hex=${setReportPkt.toCompactHex()}"
    )
    if (!sent) return@withLock false

    // Verify configured interval via GetReport feature 1 (Task 5)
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
        descriptorFormat = "FALLBACK",
        rawPayloadPreview = "",
        segmentId = deviceRegistry.currentSegmentId(),
        announcedAtMonotonicNs = SystemClock.elapsedRealtimeNanos()
      )
      listOf(fallback)
    }
    var sent = 0
    for (dev in targets) {
      if (activateDevmotionDevice(dev, targetHz, "Manual Start IMU ${targetHz}Hz")) {
        sent++
      }
    }
    return if (sent > 0) Result.success(sent) else Result.failure(IllegalStateException("Transport not connected"))
  }

  suspend fun startRawAccelGyroFallback(targetHz: Int): Result<Int> {
    val intervalUs = if (targetHz <= 0) 0 else (1_000_000 / targetHz)
    val rawTargets = deviceRegistry.findRawAccelDevices() + deviceRegistry.findRawGyroDevices()
    if (rawTargets.isEmpty()) {
      return Result.failure(IllegalStateException("No raw accel/gyro RemoteHID services announced"))
    }
    var sent = 0
    val segId = deviceRegistry.currentSegmentId()
    for (dev in rawTargets) {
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
      aapSession.recordSetReportSent("RAW_FALLBACK ${dev.serviceName} devId=${dev.deviceId}", pkt)
      if (transport.send(pkt, segId).isSuccess) {
        sent++
        appendLog("TX Raw Fallback SetReport (${dev.serviceName} devId=${dev.deviceId}): ${pkt.toCompactHex()}")
      }
    }
    return if (sent > 0) Result.success(sent) else Result.failure(IllegalStateException("Transport write failed"))
  }

  suspend fun stopImuStream() {
    startImuStream(0)
  }

  fun diagnoseExactFailureStage(): ExactDiagnosticStage {
    val td = transportDiagnostics.value
    val aap = aapSession.state.value
    val snap = aapDiagnostics.value
    val devices = deviceRegistry.devices.value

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
    scope.launch {
      connectionMutex.withLock {
        runCatching { stopImuStream() }
        transport.disconnect()
        aapSession.reset()
        appendLog("Bluetooth transport disconnected.")
      }
    }
  }

  private fun scheduleReconnect(target: PairedDeviceInfo) {
    reconnectJob?.cancel()
    reconnectJob = scope.launch {
      val delays = listOf(2000L, 4000L, 8000L, 16000L)
      for ((attempt, delayMs) in delays.withIndex()) {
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

  private fun recordPacket(pkt: TimestampedPacket, dir: String) {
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
      hexPreview = "$dir: $preview",
      fullHex = fullHex,
      summary = summary
    )
    _packetMonitor.value = (listOf(entry) + _packetMonitor.value).take(300)
  }

  fun appendLog(message: String) {
    val line = "[${timeFormat.format(Date())}] [${SystemClock.elapsedRealtimeNanos()}] $message"
    _protocolLogs.value = (_protocolLogs.value + line).takeLast(500)
  }

  private fun ByteArray.toCompactHex(): String = joinToString("") { "%02x".format(it) }
}
