package com.example.bluetooth

import com.example.protocol.AapProtocolConstants
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

enum class PacketDirection {
  RX,
  TX
}

enum class TransportBlocker {
  NONE,
  BLUETOOTH_DISABLED,
  PERMISSION_DENIED,
  DEVICE_NOT_BONDED,
  ANDROID_L2CAP_PSM_RESTRICTION,
  HIDDEN_API_BLOCKED,
  MTU_TOO_SMALL,
  SECURITY_OR_PAIRING_ERROR,
  IO_ERROR
}

enum class TransportConnectionState {
  DISCONNECTED,
  CONNECTING,
  CONNECTED,
  BLOCKED,
  ERROR
}

data class TimestampedPacket(
  val packetIndex: Long,
  val monotonicNs: Long,
  val direction: PacketDirection,
  val segmentId: Int,
  val transportId: String,
  val payload: ByteArray
) {
  override fun equals(other: Any?): Boolean {
    if (this === other) return true
    if (other !is TimestampedPacket) return false
    return packetIndex == other.packetIndex && direction == other.direction && payload.contentEquals(other.payload)
  }

  override fun hashCode(): Int = 31 * (31 * packetIndex.hashCode() + direction.hashCode()) + payload.contentHashCode()
}

data class TransportDiagnostics(
  val transportId: String = "android_classic_l2cap",
  val state: TransportConnectionState = TransportConnectionState.DISCONNECTED,
  val deviceName: String? = null,
  val deviceAddressMasked: String? = null,
  val psm: Int = AapProtocolConstants.L2CAP_PSM_AACP,
  val socketTypeCode: Int? = null,
  val socketTypeLabel: String = "Not opened",
  val socketConnected: Boolean = false,
  val selectedConstructorSignature: String = "None",
  val androidBuildSummary: String = "",
  val negotiatedRxMtu: Int? = null,
  val negotiatedTxMtu: Int? = null,
  val requiredRxMtu: Int = AapProtocolConstants.REQUIRED_RECEIVE_MTU,
  val apiMethodUsed: String = "Not attempted",
  val blocker: TransportBlocker = TransportBlocker.NONE,
  val lastErrorMessage: String? = null,
  val probeHistory: List<String> = emptyList(),
  val rxPacketCount: Long = 0,
  val txPacketCount: Long = 0
)

data class PairedDeviceInfo(
  val name: String,
  val address: String,
  val maskedAddress: String,
  val bondState: Int,
  val deviceType: Int,
  val uuids: List<String>,
  val isLikelyAirPods3: Boolean,
  val detectionReason: String
)

interface BluetoothTransport {
  val transportId: String
  val diagnostics: StateFlow<TransportDiagnostics>
  val isAdapterEnabled: Boolean get() = true
  val incomingPackets: Flow<TimestampedPacket>
  val outgoingPackets: Flow<TimestampedPacket>
  var onPacketCallback: ((TimestampedPacket) -> Unit)?

  suspend fun connect(deviceAddress: String, segmentId: Int): Result<Unit>
  suspend fun send(payload: ByteArray, segmentId: Int): Result<Unit>
  suspend fun disconnect()
  fun syncPacketCounts() {}
}
