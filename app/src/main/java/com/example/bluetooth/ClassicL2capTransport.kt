package com.example.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.example.protocol.AapProtocolConstants
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.lang.reflect.Constructor
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.atomic.AtomicLong

/**
 * Real Android Bluetooth Classic BR/EDR L2CAP transport targeting Apple AACP PSM 0x1001.
 *
 * Strictly uses Classic BR/EDR BluetoothSocket.TYPE_L2CAP (3) via HiddenApiBypass + private
 * BluetoothSocket constructors / Classic hidden factory methods (Androidpods / GreenPods / LibrePods
 * pattern). Never falls back to BLE createL2capChannel() / TYPE_L2CAP_LE.
 */
class ClassicL2capTransport(
  private val context: Context,
  override val transportId: String = "android_classic_l2cap_0x1001",
  private val packetIndexCounter: AtomicLong = AtomicLong(),
  private val onProtocolLog: (String) -> Unit
) : BluetoothTransport {

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val connectMutex = Mutex()
  private val _diagnostics = MutableStateFlow(TransportDiagnostics(transportId = transportId))
  override val diagnostics: StateFlow<TransportDiagnostics> = _diagnostics.asStateFlow()

  private val _incomingPackets = MutableSharedFlow<TimestampedPacket>(extraBufferCapacity = 256)
  override val incomingPackets: Flow<TimestampedPacket> = _incomingPackets.asSharedFlow()

  private val _outgoingPackets = MutableSharedFlow<TimestampedPacket>(extraBufferCapacity = 128)
  override val outgoingPackets: Flow<TimestampedPacket> = _outgoingPackets.asSharedFlow()

  private val rxPacketCounter = AtomicLong(0)
  private val txPacketCounter = AtomicLong(0)
  private val socketGeneration = AtomicLong(0)
  override var onPacketCallback: ((TimestampedPacket) -> Unit)? = null
  private var activeSocket: BluetoothSocket? = null
  private var outputStream: OutputStream? = null
  private var readJob: Job? = null
  @Volatile
  private var currentSegmentId: Int = 1

  private val bluetoothAdapter: BluetoothAdapter?
    get() = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

  override val isAdapterEnabled: Boolean
    @SuppressLint("MissingPermission")
    get() = runCatching { bluetoothAdapter?.isEnabled == true }.getOrDefault(false)

  fun hasBluetoothConnectPermission(): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      ContextCompat.checkSelfPermission(
        context,
        android.Manifest.permission.BLUETOOTH_CONNECT
      ) == PackageManager.PERMISSION_GRANTED
    } else {
      ContextCompat.checkSelfPermission(
        context,
        android.Manifest.permission.BLUETOOTH
      ) == PackageManager.PERMISSION_GRANTED
    }
  }

  private data class ClassicSocketCandidate(
    val description: String,
    val constructorSignature: String,
    val factory: () -> BluetoothSocket?
  )

  @SuppressLint("MissingPermission")
  override suspend fun connect(deviceAddress: String, segmentId: Int): Result<Unit> =
    withContext(Dispatchers.IO) {
      connectMutex.withLock {
        closeSocketOnly()
        currentSegmentId = segmentId
        val probeNotes = mutableListOf<String>()

        if (!hasBluetoothConnectPermission()) {
          val msg = "BLUETOOTH_CONNECT permission not granted."
          updateDiag(
            state = TransportConnectionState.BLOCKED,
            blocker = TransportBlocker.PERMISSION_DENIED,
            error = msg,
            probes = probeNotes + msg
          )
          return@withLock Result.failure(SecurityException(msg))
        }

        val adapter = bluetoothAdapter
        if (adapter == null || !isAdapterEnabled) {
          val msg = "Bluetooth adapter unavailable or disabled."
          updateDiag(
            state = TransportConnectionState.BLOCKED,
            blocker = TransportBlocker.BLUETOOTH_DISABLED,
            error = msg,
            probes = probeNotes + msg
          )
          return@withLock Result.failure(IllegalStateException(msg))
        }

        val device: BluetoothDevice = try {
          adapter.getRemoteDevice(deviceAddress)
        } catch (e: IllegalArgumentException) {
          val msg = "Invalid Bluetooth address: ${e.message}"
          updateDiag(
            state = TransportConnectionState.ERROR,
            blocker = TransportBlocker.IO_ERROR,
            error = msg,
            probes = probeNotes + msg
          )
          return@withLock Result.failure(e)
        }

        // Ensure HiddenApiBypass exemptions are active before inspecting constructors/methods
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
          val bypassRes = runCatching {
            HiddenApiBypass.addHiddenApiExemptions(
              "Landroid/bluetooth/BluetoothSocket;",
              "Landroid/bluetooth/BluetoothDevice;"
            )
          }
          probeNotes += if (bypassRes.isSuccess) {
            "HiddenApiBypass exemptions enabled for BluetoothSocket & BluetoothDevice"
          } else {
            "HiddenApiBypass exemption warning: ${bypassRes.exceptionOrNull()?.message}"
          }
        }

        val masked = maskAddress(deviceAddress)
        val deviceName = runCatching { device.name }.getOrNull() ?: "Bluetooth Device"
        val buildSummary = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}, ${Build.DISPLAY}, ${Build.MANUFACTURER} ${Build.MODEL})"
        probeNotes += "Build: $buildSummary | Target PSM: 0x${AapProtocolConstants.L2CAP_PSM_AACP.toString(16)} (${AapProtocolConstants.L2CAP_PSM_AACP})"
        onProtocolLog("Target Classic BR/EDR L2CAP PSM=0x${AapProtocolConstants.L2CAP_PSM_AACP.toString(16)} | $buildSummary")

        _diagnostics.value = _diagnostics.value.copy(
          state = TransportConnectionState.CONNECTING,
          deviceName = deviceName,
          deviceAddressMasked = masked,
          androidBuildSummary = buildSummary,
          socketConnected = false,
          socketTypeCode = null,
          socketTypeLabel = "Probing Classic TYPE_L2CAP...",
          selectedConstructorSignature = "Inspecting...",
          blocker = TransportBlocker.NONE,
          lastErrorMessage = null
        )

        runCatching { adapter.cancelDiscovery() }

        val candidates = buildClassicL2capCandidates(
          device = device,
          psm = AapProtocolConstants.L2CAP_PSM_AACP,
          probeNotes = probeNotes
        )

        if (candidates.isEmpty()) {
          val errMsg = "No Classic BR/EDR TYPE_L2CAP (3) constructors or hidden L2CAP methods accessible on this Android build."
          probeNotes += errMsg
          updateDiag(
            state = TransportConnectionState.BLOCKED,
            apiMethod = "HiddenApiBypass Classic TYPE_L2CAP probe (none usable)",
            constructorSig = "Unavailable",
            blocker = TransportBlocker.HIDDEN_API_BLOCKED,
            error = errMsg,
            probes = probeNotes
          )
          onProtocolLog(errMsg)
          return@withLock Result.failure(IllegalStateException(errMsg))
        }

        var lastFailure: Throwable? = null
        var lastMethodUsed = candidates.first().description
        var lastConstructorSig = candidates.first().constructorSignature

        for (candidate in candidates) {
          lastMethodUsed = candidate.description
          lastConstructorSig = candidate.constructorSignature

          val socket: BluetoothSocket? = try {
            candidate.factory()
          } catch (ite: InvocationTargetException) {
            val target = ite.targetException ?: ite
            probeNotes += "Candidate [${candidate.description}] creation threw ${target.javaClass.simpleName}: ${target.message}"
            onProtocolLog("Classic L2CAP ctor [${candidate.description}] failed: ${target.javaClass.simpleName}: ${target.message}")
            lastFailure = target
            null
          } catch (t: Throwable) {
            probeNotes += "Candidate [${candidate.description}] creation error: ${t.javaClass.simpleName}: ${t.message}"
            onProtocolLog("Classic L2CAP ctor [${candidate.description}] error: ${t.javaClass.simpleName}: ${t.message}")
            lastFailure = t
            null
          }

          if (socket == null) continue

          val preConnType = runCatching { socket.connectionType }.getOrNull()
          val preTypeLabel = describeSocketType(preConnType)
          // Never connect a BLE L2CAP CoC socket (TYPE_L2CAP_LE = 4)
          if (preConnType == 4) {
            val msg = "Rejected [${candidate.description}]: socket connectionType=$preTypeLabel instead of Classic TYPE_L2CAP (3)"
            probeNotes += msg
            onProtocolLog(msg)
            runCatching { socket.close() }
            continue
          }

          try {
            onProtocolLog(
              "Connecting [${candidate.description}] | ctor=${candidate.constructorSignature} | " +
                "type=$preTypeLabel | PSM=0x1001 -> $deviceName ($masked)..."
            )
            socket.connect()

            val postConnType = runCatching { socket.connectionType }.getOrNull()
            val postTypeLabel = describeSocketType(postConnType)
            val isSockConnected = runCatching { socket.isConnected }.getOrDefault(false)
            if (!isSockConnected || postConnType == 4) {
              val msg = "Post-connect invalid state: isConnected=$isSockConnected, type=$postTypeLabel"
              probeNotes += msg
              onProtocolLog(msg)
              runCatching { socket.close() }
              lastFailure = IOException(msg)
              continue
            }

            val rxMtu = socket.maxReceivePacketSize
            val txMtu = socket.maxTransmitPacketSize
            probeNotes += "SUCCESS [${candidate.description}] ctor=${candidate.constructorSignature} | " +
              "type=$postTypeLabel | isConnected=$isSockConnected | PSM=0x1001 | RX_MTU=$rxMtu | TX_MTU=$txMtu"
            onProtocolLog(
              "Classic L2CAP CONNECTED via [${candidate.description}] | type=$postTypeLabel | " +
                "isConnected=$isSockConnected | PSM=0x1001 | RX_MTU=$rxMtu | TX_MTU=$txMtu " +
                "(required=${AapProtocolConstants.REQUIRED_RECEIVE_MTU})"
            )

            val mtuBlocker = if (rxMtu in 1 until AapProtocolConstants.REQUIRED_RECEIVE_MTU) {
              probeNotes += "WARNING: RX MTU ($rxMtu) < ${AapProtocolConstants.REQUIRED_RECEIVE_MTU}. AirPods 3 may withhold devmotion6."
              TransportBlocker.MTU_TOO_SMALL
            } else {
              TransportBlocker.NONE
            }

            activeSocket = socket
            outputStream = socket.outputStream
            _diagnostics.value = _diagnostics.value.copy(
              state = TransportConnectionState.CONNECTED,
              socketTypeCode = postConnType,
              socketTypeLabel = postTypeLabel,
              socketConnected = true,
              selectedConstructorSignature = candidate.constructorSignature,
              androidBuildSummary = buildSummary,
              negotiatedRxMtu = rxMtu,
              negotiatedTxMtu = txMtu,
              apiMethodUsed = candidate.description,
              blocker = mtuBlocker,
              lastErrorMessage = if (mtuBlocker == TransportBlocker.MTU_TOO_SMALL) {
                "Negotiated RX MTU $rxMtu < ${AapProtocolConstants.REQUIRED_RECEIVE_MTU} bytes required by AirPods 3"
              } else null,
              probeHistory = probeNotes.toList()
            )
            startReaderLoop(socket.inputStream, rxMtu)
            return@withLock Result.success(Unit)
          } catch (t: Throwable) {
            runCatching { socket.close() }
            val msg = "${t.javaClass.simpleName}: ${t.message}"
            probeNotes += "connect() failed for [${candidate.description}] ($preTypeLabel): $msg"
            onProtocolLog("Classic L2CAP connect() failed [${candidate.description}]: $msg")
            lastFailure = t
          }
        }

        val finalError = lastFailure ?: IOException("All Classic BR/EDR L2CAP 0x1001 candidates failed.")
        val finalMsg = "${finalError.javaClass.simpleName}: ${finalError.message}"
        val classified = classifyThrowable(finalError)
        updateDiag(
          state = if (classified == TransportBlocker.IO_ERROR) TransportConnectionState.ERROR else TransportConnectionState.BLOCKED,
          apiMethod = lastMethodUsed,
          constructorSig = lastConstructorSig,
          blocker = classified,
          error = finalMsg,
          probes = probeNotes
        )
        Result.failure(finalError)
      }
    }

  /**
   * Inspects BluetoothSocket constructors and BluetoothDevice hidden L2CAP methods at runtime via
   * HiddenApiBypass and constructs Classic BR/EDR TYPE_L2CAP (3) candidates only.
   * Deliberately excludes createL2capChannel() / BLE CoC sockets.
   */
  @SuppressLint("MissingPermission")
  private fun buildClassicL2capCandidates(
    device: BluetoothDevice,
    psm: Int,
    probeNotes: MutableList<String>
  ): List<ClassicSocketCandidate> {
    val typeL2cap = resolveClassicL2capTypeConstant(probeNotes)
    val appleAapUuid = ParcelUuid.fromString(AapProtocolConstants.APPLE_AAP_SERVICE_UUID)
    val list = mutableListOf<ClassicSocketCandidate>()

    // 1. Proven Pixel 8 / Android 17 API 37 hardware-working route FIRST (RX MTU 8087B, TX MTU 1017B)
    val hiddenMethods = runCatching {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        HiddenApiBypass.getDeclaredMethods(BluetoothDevice::class.java).filterIsInstance<java.lang.reflect.Method>()
      } else {
        BluetoothDevice::class.java.declaredMethods.toList()
      }
    }.getOrDefault(emptyList())

    hiddenMethods.firstOrNull {
      it.name == "createL2capSocket" && it.parameterTypes.contentEquals(arrayOf(Int::class.javaPrimitiveType))
    }?.let { method ->
      method.isAccessible = true
      list += ClassicSocketCandidate(
        description = "BluetoothDevice.createL2capSocket(0x1001) [Verified Primary]",
        constructorSignature = "BluetoothDevice.createL2capSocket(int)"
      ) {
        runCatching { method.invoke(device, psm) as? BluetoothSocket }.getOrElse {
          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            HiddenApiBypass.invoke(BluetoothDevice::class.java, device, "createL2capSocket", psm) as? BluetoothSocket
          } else null
        }
      }
    }

    hiddenMethods.firstOrNull {
      it.name == "createInsecureL2capSocket" && it.parameterTypes.contentEquals(arrayOf(Int::class.javaPrimitiveType))
    }?.let { method ->
      method.isAccessible = true
      list += ClassicSocketCandidate(
        description = "BluetoothDevice.createInsecureL2capSocket(0x1001)",
        constructorSignature = "BluetoothDevice.createInsecureL2capSocket(int)"
      ) {
        runCatching { method.invoke(device, psm) as? BluetoothSocket }.getOrElse {
          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            HiddenApiBypass.invoke(BluetoothDevice::class.java, device, "createInsecureL2capSocket", psm) as? BluetoothSocket
          } else null
        }
      }
    }

    // 2. Diagnostic fallbacks: private BluetoothSocket constructors (Androidpods / GreenPods / LibrePods)
    val declaredCtors: List<Constructor<*>> = runCatching {
      val fromBypass = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        HiddenApiBypass.getDeclaredMethods(BluetoothSocket::class.java)
          .filterIsInstance<Constructor<*>>()
      } else emptyList()
      val fromStd = BluetoothSocket::class.java.declaredConstructors.toList()
      (fromBypass + fromStd).distinctBy { formatConstructorSignature(it) }
    }.getOrElse {
      probeNotes += "Constructor inspection fallback: ${it.message}"
      BluetoothSocket::class.java.declaredConstructors.toList()
    }

    probeNotes += "Inspected ${declaredCtors.size} BluetoothSocket constructor(s):"
    declaredCtors.forEachIndexed { index, ctor ->
      val sig = formatConstructorSignature(ctor)
      probeNotes += "  ctor[$index]: $sig"
      onProtocolLog("BluetoothSocket ctor[$index]: $sig")
    }

    fun invokeCtor(ctor: Constructor<*>, vararg args: Any?): BluetoothSocket? {
      return try {
        ctor.isAccessible = true
        ctor.newInstance(*args) as? BluetoothSocket
      } catch (t: IllegalAccessException) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && args.none { it == null }) {
          HiddenApiBypass.newInstance(BluetoothSocket::class.java, *args) as? BluetoothSocket
        } else {
          throw t
        }
      }
    }

    for (ctor in declaredCtors) {
      val params = ctor.parameterTypes
      val sig = formatConstructorSignature(ctor)
      ctor.isAccessible = true

      val hasFd = params.size >= 7 &&
        params[0] == Int::class.javaPrimitiveType &&
        params[1] == Int::class.javaPrimitiveType &&
        params[2] == Boolean::class.javaPrimitiveType &&
        params[3] == Boolean::class.javaPrimitiveType &&
        params[4] == BluetoothDevice::class.java &&
        params[5] == Int::class.javaPrimitiveType &&
        params[6] == ParcelUuid::class.java

      val noFd = params.size >= 6 &&
        params[0] == Int::class.javaPrimitiveType &&
        params[1] == Boolean::class.javaPrimitiveType &&
        params[2] == Boolean::class.javaPrimitiveType &&
        params[3] == BluetoothDevice::class.java &&
        params[4] == Int::class.javaPrimitiveType &&
        params[5] == ParcelUuid::class.java

      if (!hasFd && !noFd) continue

      val baseCount = if (hasFd) 7 else 6
      val trailingSupported = (baseCount until params.size).all { idx ->
        params[idx] == Boolean::class.javaPrimitiveType ||
          params[idx].name == "android.content.AttributionSource"
      }
      if (!trailingSupported) continue

      val trailingArgs: Array<Any?> = Array(params.size - baseCount) { offset ->
        val p = params[baseCount + offset]
        when {
          p == Boolean::class.javaPrimitiveType -> false
          p.name == "android.content.AttributionSource" && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            runCatching { context.attributionSource }.getOrNull()
          else -> null
        }
      }

      fun buildArgs(auth: Boolean, encrypt: Boolean, uuid: ParcelUuid?): Array<Any?> {
        val core: List<Any?> = if (hasFd) {
          listOf(typeL2cap, -1, auth, encrypt, device, psm, uuid)
        } else {
          listOf(typeL2cap, auth, encrypt, device, psm, uuid)
        }
        return (core + trailingArgs).toTypedArray()
      }

      val fdTag = if (hasFd) ", fd=-1" else ""
      val extraTag = if (trailingArgs.isNotEmpty()) ", +${trailingArgs.size}extra" else ""

      list += ClassicSocketCandidate(
        description = "BluetoothSocket(TYPE_L2CAP=$typeL2cap$fdTag, auth=true, encrypt=true, port=0x1001, uuid=AACP$extraTag)",
        constructorSignature = sig
      ) {
        invokeCtor(ctor, *buildArgs(auth = true, encrypt = true, uuid = appleAapUuid))
      }
      list += ClassicSocketCandidate(
        description = "BluetoothSocket(TYPE_L2CAP=$typeL2cap$fdTag, auth=true, encrypt=true, port=0x1001, uuid=null$extraTag)",
        constructorSignature = sig
      ) {
        invokeCtor(ctor, *buildArgs(auth = true, encrypt = true, uuid = null))
      }
      list += ClassicSocketCandidate(
        description = "BluetoothSocket(TYPE_L2CAP=$typeL2cap$fdTag, auth=false, encrypt=false, port=0x1001, uuid=AACP$extraTag)",
        constructorSignature = sig
      ) {
        invokeCtor(ctor, *buildArgs(auth = false, encrypt = false, uuid = appleAapUuid))
      }
      list += ClassicSocketCandidate(
        description = "BluetoothSocket(TYPE_L2CAP=$typeL2cap$fdTag, auth=false, encrypt=false, port=0x1001, uuid=null$extraTag)",
        constructorSignature = sig
      ) {
        invokeCtor(ctor, *buildArgs(auth = false, encrypt = false, uuid = null))
      }
    }

    return list
  }

  private fun resolveClassicL2capTypeConstant(probeNotes: MutableList<String>): Int {
    val typeVal = runCatching {
      BluetoothSocket::class.java.getField("TYPE_L2CAP").getInt(null)
    }.getOrDefault(BluetoothSocket.TYPE_L2CAP)
    probeNotes += "Resolved BluetoothSocket.TYPE_L2CAP constant = $typeVal (Classic BR/EDR L2CAP)"
    return typeVal
  }

  private fun formatConstructorSignature(ctor: Constructor<*>): String =
    "BluetoothSocket(${ctor.parameterTypes.joinToString(", ") { it.simpleName }})"

  private fun describeSocketType(typeCode: Int?): String = when (typeCode) {
    BluetoothSocket.TYPE_RFCOMM -> "TYPE_RFCOMM (1)"
    BluetoothSocket.TYPE_SCO -> "TYPE_SCO (2)"
    BluetoothSocket.TYPE_L2CAP -> "TYPE_L2CAP (3 - Classic BR/EDR)"
    4 -> "TYPE_L2CAP_LE (4 - BLE CoC)"
    null -> "UNKNOWN"
    else -> "TYPE_$typeCode"
  }

  private fun startReaderLoop(inputStream: InputStream, negotiatedRxMtu: Int) {
    readJob?.cancel()
    val generation = socketGeneration.get()
    val segment = currentSegmentId
    readJob = scope.launch {
      val bufferSize = maxOf(8192, negotiatedRxMtu.coerceAtLeast(0) + 1024)
      val buffer = ByteArray(bufferSize)
      onProtocolLog("Started single continuous Classic L2CAP reader (bufferSize=$bufferSize B, negotiatedRxMtu=$negotiatedRxMtu B)")
      try {
        while (isActive) {
          val bytesRead = inputStream.read(buffer)
          if (!isActive || socketGeneration.get() != generation) break
          if (bytesRead <= 0) {
            if (bytesRead < 0) throw java.io.EOFException("L2CAP stream EOF")
            continue
          }
          val ts = SystemClock.elapsedRealtimeNanos()
          val payload = buffer.copyOfRange(0, bytesRead)
          val idx = packetIndexCounter.incrementAndGet()
          rxPacketCounter.incrementAndGet()
          val packet = TimestampedPacket(
            packetIndex = idx,
            monotonicNs = ts,
            direction = PacketDirection.RX,
            segmentId = segment,
            transportId = transportId,
            payload = payload
          )
          onPacketCallback?.invoke(packet)
          _incomingPackets.tryEmit(packet)
        }
      } catch (ce: CancellationException) {
        throw ce
      } catch (e: Exception) {
        if (isActive) reportIoError(generation, e)
      }
    }
  }

  override fun syncPacketCounts() {
    val rx = rxPacketCounter.get()
    val tx = txPacketCounter.get()
    _diagnostics.update { current ->
      if (current.rxPacketCount != rx || current.txPacketCount != tx) current.copy(rxPacketCount = rx, txPacketCount = tx)
      else current
    }
  }

  override suspend fun send(payload: ByteArray, segmentId: Int): Result<Unit> =
    withContext(Dispatchers.IO) {
      val generation = socketGeneration.get()
      if (segmentId != currentSegmentId) return@withContext Result.failure(IllegalStateException("Stale L2CAP segment"))
      val out = outputStream
        ?: return@withContext Result.failure(IllegalStateException("L2CAP output stream not open"))
      return@withContext try {
        out.write(payload)
        out.flush()
        if (socketGeneration.get() != generation) return@withContext Result.failure(IllegalStateException("L2CAP connection changed"))
        val ts = SystemClock.elapsedRealtimeNanos()
        val idx = packetIndexCounter.incrementAndGet()
        val tx = txPacketCounter.incrementAndGet()
        val packet = TimestampedPacket(
          packetIndex = idx,
          monotonicNs = ts,
          direction = PacketDirection.TX,
          segmentId = segmentId,
          transportId = transportId,
          payload = payload.copyOf()
        )
        onPacketCallback?.invoke(packet)
        _outgoingPackets.tryEmit(packet)
        _diagnostics.update { current ->
          if (socketGeneration.get() == generation) current.copy(txPacketCount = tx) else current
        }
        Result.success(Unit)
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (e: Exception) {
        reportIoError(generation, e)
        Result.failure(e)
      }
    }

  private fun closeSocketOnly() {
    socketGeneration.incrementAndGet()
    readJob?.cancel()
    readJob = null
    runCatching { activeSocket?.close() }
    activeSocket = null
    outputStream = null
  }

  private fun reportIoError(generation: Long, error: Exception) {
    if (socketGeneration.get() != generation) return
    onProtocolLog("L2CAP I/O terminated: ${error.javaClass.simpleName}: ${error.message}")
    _diagnostics.update { current ->
      if (socketGeneration.get() == generation) current.copy(
        state = TransportConnectionState.ERROR,
        blocker = TransportBlocker.IO_ERROR,
        socketConnected = false,
        lastErrorMessage = error.message
      ) else current
    }
  }

  override suspend fun disconnect() = withContext(Dispatchers.IO) {
    closeSocketOnly()
    _diagnostics.value = _diagnostics.value.copy(
      state = TransportConnectionState.DISCONNECTED,
      socketConnected = false
    )
  }

  private fun classifyThrowable(t: Throwable): TransportBlocker {
    val msg = (t.message ?: "").lowercase()
    return when {
      t is SecurityException || msg.contains("permission") || msg.contains("privileged") ->
        TransportBlocker.PERMISSION_DENIED
      msg.contains("hidden") || t is NoSuchMethodException || t is IllegalAccessException ->
        TransportBlocker.HIDDEN_API_BLOCKED
      msg.contains("psm") || msg.contains("ble") ->
        TransportBlocker.ANDROID_L2CAP_PSM_RESTRICTION
      msg.contains("auth") || msg.contains("encrypt") || msg.contains("bond") || msg.contains("pairing") ->
        TransportBlocker.SECURITY_OR_PAIRING_ERROR
      else -> TransportBlocker.IO_ERROR
    }
  }

  private fun updateDiag(
    state: TransportConnectionState,
    apiMethod: String = _diagnostics.value.apiMethodUsed,
    constructorSig: String = _diagnostics.value.selectedConstructorSignature,
    blocker: TransportBlocker,
    error: String?,
    probes: List<String>
  ) {
    _diagnostics.value = _diagnostics.value.copy(
      state = state,
      apiMethodUsed = apiMethod,
      selectedConstructorSignature = constructorSig,
      socketConnected = false,
      blocker = blocker,
      lastErrorMessage = error,
      probeHistory = probes
    )
  }

  private fun maskAddress(addr: String): String {
    val parts = addr.split(":")
    return if (parts.size == 6) "${parts[0]}:${parts[1]}:XX:XX:${parts[4]}:${parts[5]}" else "XX:XX"
  }
}
