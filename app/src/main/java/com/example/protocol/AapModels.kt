package com.example.protocol

enum class EarbudSide(val code: Int, val label: String) {
  RIGHT(1, "RIGHT"),
  LEFT(2, "LEFT"),
  UNKNOWN(0, "UNKNOWN");

  companion object {
    /** MousePods verified mapping: LocationID 1 = Right, LocationID 2 = Left */
    fun fromLocationId(locationId: Int?): EarbudSide =
      when (locationId) {
        1 -> RIGHT
        2 -> LEFT
        else -> UNKNOWN
      }

    /**
     * Header side flags (body offset 3) are preserved for research but are NOT conclusive
     * physical earbud identity (hardware captures show SideFlag=0x0 for both RIGHT and LEFT).
     */
    fun fromRemoteHidSideFlag(@Suppress("UNUSED_PARAMETER") sideFlag: Int): EarbudSide = UNKNOWN
  }
}

enum class EarbudIdentitySource(val label: String) {
  DEVICE_CONNECT_LOCATION_ID("Active DeviceConnect LocationID"),
  SERIAL_HASH_MATCH("Serial hash matched historical LocationID"),
  AMBIGUOUS_PRE_DEVICE_CONNECT("Awaiting DeviceConnect in current segment"),
  AMBIGUOUS_SHARED_ROUTE("Two earbud descriptors claim the same route"),
  AMBIGUOUS_CLEAR_SIDE_BIT("Bit 6 clear without active descriptor"),
  UNRESOLVED("Unresolved")
}

enum class RemoteHidKind(val code: Int) {
  HOST_OR_DEVICE_CONNECT(0),
  DEVICE_DISCONNECT(1),
  INPUT_REPORT(2),
  SET_REPORT(3),
  GET_REPORT(4),
  DEVICE_CONFIRM_CONNECT(5),
  UNKNOWN(-1);

  companion object {
    fun fromCode(code: Int): RemoteHidKind = entries.firstOrNull { it.code == code } ?: UNKNOWN
  }
}

enum class AapSessionState {
  DISCONNECTED,
  TRANSPORT_CONNECTING,
  SOCKET_OPEN,
  HANDSHAKE_SENT,
  HANDSHAKE_ACKED,
  FEATURES_ENABLED,
  NOTIFICATIONS_ENABLED,
  REMOTE_HID_HOST_CONNECTED,
  SENSORS_READY,
  STREAMING,
  BLOCKED,
  ERROR
}

object AapProtocolConstants {
  const val L2CAP_PSM_AACP: Int = 0x1001
  const val APPLE_AAP_SERVICE_UUID: String = "74ec2172-0bad-4d01-8f77-997b2be0722a"
  const val REQUIRED_RECEIVE_MTU: Int = 2582
  const val LINUX_DEFAULT_MTU: Int = 672
  const val AIRPODS_3_PRODUCT_ID: Int = 0x2013

  const val RTBUDDY_DESCRIPTOR_SENSOR: Int = 0x00000800
  const val RTBUDDY_DESCRIPTOR_NON_SENSOR: Int = 0x00000400
  const val RTBUDDY_DESCRIPTOR_SENSORDATA_WX: Int = 0x00100000

  val AAP_HEADER = byteArrayOf(0x04, 0x00, 0x04, 0x00)

  val OPCODE_HANDSHAKE = byteArrayOf(0x00, 0x00, 0x04, 0x00, 0x01, 0x00, 0x02, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00)
  val OPCODE_HANDSHAKE_ACK_PREFIX = byteArrayOf(0x01, 0x00, 0x04, 0x00)
  val OPCODE_BATTERY_PREFIX = byteArrayOf(0x04, 0x00, 0x04, 0x00, 0x04, 0x00)
  val OPCODE_EAR_DETECTION_PREFIX = byteArrayOf(0x04, 0x00, 0x04, 0x00, 0x06, 0x00)
  val OPCODE_PRIMARY_EARBUD_PREFIX = byteArrayOf(0x04, 0x00, 0x04, 0x00, 0x08, 0x00)
  val OPCODE_REMOTE_HID_PREFIX = byteArrayOf(0x04, 0x00, 0x04, 0x00, 0x17, 0x00)

  /** Feature configuration (0x4D, 14 bytes matching MousePods) & notification enable (0x0F) */
  val PACKET_SET_FEATURES = byteArrayOf(
    0x04, 0x00, 0x04, 0x00,
    0x4D, 0x00, 0xD7.toByte(), 0x00,
    0x00, 0x00, 0x00, 0x00, 0x00, 0x00
  )
  val PACKET_ENABLE_NOTIFICATIONS = byteArrayOf(
    0x04, 0x00, 0x04, 0x00, 0x0F, 0x00,
    0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()
  )

  /** Well-known fallback device IDs from MousePods captures (never used as sole identifier) */
  const val FALLBACK_DEVICE_ID_ACCEL = 4
  const val FALLBACK_DEVICE_ID_GYRO = 5
  const val FALLBACK_DEVICE_ID_CMA = 6
  const val FALLBACK_DEVICE_ID_DEVMOTION6 = 7
}

data class VirtualHidDevice(
  val deviceId: Int,
  val rawDeviceId: Int,
  val rawSideBit: Int,
  val side: EarbudSide,
  val locationId: Int?,
  val serviceName: String,
  val accessoryService: String?,
  val product: String?,
  val vendorId: Int?,
  val productId: Int?,
  val maxReportSize: Int?,
  val serialHash: String?,
  val headerSideFlag: Int,
  val reportDescriptorBytes: ByteArray,
  val parsedDescriptor: ParsedHidDescriptor?,
  val descriptorFormat: String,
  val rawPayloadPreview: String,
  val connectionSegmentId: Int,
  val segmentId: Int, // sensorSegmentId
  val announcedAtMonotonicNs: Long
) {
  val descriptorLength: Int get() = reportDescriptorBytes.size

  private val resolvedServiceLabel: String
    get() = (accessoryService ?: serviceName).lowercase()

  private val isGenericFallbackName: Boolean
    get() = resolvedServiceLabel.startsWith("remote_hid_") || resolvedServiceLabel.startsWith("unrecognized_")

  val isDevmotion6: Boolean
    get() = resolvedServiceLabel.contains("devmotion6") ||
      (product?.contains("devmotion6", ignoreCase = true) == true) ||
      (isGenericFallbackName && rawDeviceId == AapProtocolConstants.FALLBACK_DEVICE_ID_DEVMOTION6)

  val isRawAccel: Boolean
    get() = (resolvedServiceLabel.contains("accel") && !resolvedServiceLabel.contains("cma")) ||
      (isGenericFallbackName && rawDeviceId == AapProtocolConstants.FALLBACK_DEVICE_ID_ACCEL)

  val isRawGyro: Boolean
    get() = resolvedServiceLabel.contains("gyro") ||
      (isGenericFallbackName && rawDeviceId == AapProtocolConstants.FALLBACK_DEVICE_ID_GYRO)

  val isCma: Boolean
    get() = resolvedServiceLabel.contains("cma") ||
      (isGenericFallbackName && rawDeviceId == AapProtocolConstants.FALLBACK_DEVICE_ID_CMA)

  override fun equals(other: Any?): Boolean {
    if (this === other) return true
    if (other !is VirtualHidDevice) return false
    return deviceId == other.deviceId &&
      segmentId == other.segmentId &&
      connectionSegmentId == other.connectionSegmentId &&
      serviceName == other.serviceName
  }

  override fun hashCode(): Int =
    31 * (31 * (31 * deviceId + segmentId) + connectionSegmentId) + serviceName.hashCode()
}

data class RemoteHidSubPacket(
  val deviceId: Int,
  val rawDeviceId: Int,
  val rawSideBit: Int,
  val sideFromDeviceIdBit: EarbudSide,
  val sideFromHeaderFlag: EarbudSide,
  val headerSideFlag: Int,
  val totalLength: Int,
  val kind: RemoteHidKind,
  val hasTimestamp: Boolean,
  val isResponse: Boolean,
  val hasStatus: Boolean,
  val statusByte: Int?,
  val reportId: Int?,
  val deviceTimestampRaw: Long?,
  val payload: ByteArray,
  val generationCounter: Int,
  val transportVersion: Int,
  val rawPacketIndex: Long = 0L,
  val subPacketIndex: Int = 0
) {
  override fun equals(other: Any?): Boolean {
    if (this === other) return true
    if (other !is RemoteHidSubPacket) return false
    return deviceId == other.deviceId &&
      subPacketIndex == other.subPacketIndex &&
      rawPacketIndex == other.rawPacketIndex &&
      kind == other.kind &&
      payload.contentEquals(other.payload)
  }

  override fun hashCode(): Int =
    31 * (31 * (31 * deviceId + subPacketIndex) + kind.hashCode()) + payload.contentHashCode()
}

/**
 * Immutable reception-time resolved event carrying the verified active device and physical earbud
 * identity resolved before any subsequent primary-switch mutation can alter the active registry.
 */
data class DispatchedRemoteHidReport(
  val subPacket: RemoteHidSubPacket,
  val activeDevice: VirtualHidDevice?,
  val resolvedSide: EarbudSide,
  val identitySource: EarbudIdentitySource,
  val connectionSegmentId: Int,
  val sensorSegmentId: Int,
  val sensorId: String,
  val arrivalMonotonicNs: Long,
  val wasReassembledFragment: Boolean = false,
  val wasCoalescedFrame: Boolean = false
)

data class BatteryNotification(
  val leftPercent: Int?,
  val leftCharging: Boolean?,
  val rightPercent: Int?,
  val rightCharging: Boolean?,
  val casePercent: Int?,
  val caseCharging: Boolean?
)

data class RawInputReportDiagnostic(
  val sequenceIndex: Long,
  val monotonicNs: Long,
  val rawPacketIndex: Long,
  val subPacketIndex: Int,
  val deviceId: Int,
  val rawDeviceId: Int,
  val rawSideBit: Int,
  val headerSideFlag: Int,
  val sideLabel: String,
  val identitySource: String,
  val hasTimestamp: Boolean,
  val reportId: Int?,
  val payloadLength: Int,
  val payloadHex: String,
  val outcome: String
)

enum class ExactDiagnosticStage(val label: String) {
  NOT_CONNECTED("Not connected / idle"),
  SOCKET_BLOCKED("L2CAP PSM 0x1001 socket creation or connect blocked"),
  MTU_INSUFFICIENT("L2CAP RX MTU < 2582 bytes (only small RemoteHID services expected)"),
  AACP_INIT_PENDING("AACP Handshake / Features / Notifications / HostConnect in progress"),
  AWAITING_DEVICE_CONNECT("HostConnect sent; awaiting DeviceConnect announcements"),
  MOTION_SERVICE_ABSENT("Only non-motion services received; devmotion6 absent"),
  DEVMOTION6_ABSENT_RAW_ONLY("devmotion6 absent; raw accel/gyro services present"),
  SET_REPORT_PENDING("devmotion6 announced; SetReport 10000us pending/failed"),
  NO_INPUT_REPORTS("SetReport sent; 0 RemoteHID InputReports received"),
  INPUT_REPORTS_REJECTED("InputReports received but rejected/malformed by decoder"),
  DECODED_VALUES_UNCHANGED("InputReports decoded but motion values are unchanged/stationary"),
  STREAM_STALE("No recent fused motion samples"),
  STREAMING_LIVE("Motion data decoded and propagating to UI")
}

data class AapDiagnosticsSnapshot(
  val handshakeSentHex: String? = null,
  val handshakeAckReceived: Boolean = false,
  val handshakeAckHex: String? = null,
  val setFeaturesSentHex: String? = null,
  val enableNotificationsSentHex: String? = null,
  val hostConnectSentHex: String? = null,
  val hostConnectGeneration: Int? = null,
  val lastSetReportTarget: String? = null,
  val lastSetReportTxHex: String? = null,
  val setReportResponseCount: Long = 0,
  val lastSetReportResponseHex: String? = null,
  val lastSetReportStatusByte: Int? = null,
  val lastGetReportTxHex: String? = null,
  val getReportResponseCount: Long = 0,
  val lastGetReportResponseHex: String? = null,
  val lastGetReportVerifiedIntervalUs: Int? = null,
  val totalInputReportsReceived: Long = 0,
  val rejectedInputReports: Long = 0,
  val decodedUnchangedInputReports: Long = 0,
  val decodedPropagatedInputReports: Long = 0,
  val reassembledAacpFrames: Long = 0,
  val fragmentedAacpFrames: Long = 0,
  val coalescedAacpFrames: Long = 0,
  val reassemblyResyncEvents: Long = 0,
  val primarySwitchCount: Long = 0,
  val connectionSegmentId: Int = 1,
  val sensorSegmentId: Int = 1,
  val firstTenRawInputReports: List<RawInputReportDiagnostic> = emptyList(),
  val unrecognizedDescriptors: List<String> = emptyList(),
  val recentDecoderErrors: List<String> = emptyList()
)
