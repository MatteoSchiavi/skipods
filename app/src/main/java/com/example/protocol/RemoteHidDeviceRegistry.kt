package com.example.protocol

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap

/**
 * Maintains two strictly separate stores:
 * 1. `activeDevices`: ONLY currently active virtual HID endpoints in the active sensor segment.
 *    Obsolete associations are invalidated on primary earbud switches or disconnects so stale
 *    LEFT/RIGHT descriptors sharing the same wire device ID (e.g. id=7) are never reused.
 * 2. `historicalCatalog`: Immutable append-only discovery catalog across segments for diagnostics.
 */
class RemoteHidDeviceRegistry {

  private val activeByWireId = ConcurrentHashMap<Int, VirtualHidDevice>()
  private val historicalEntries = mutableListOf<VirtualHidDevice>()
  private val verifiedSerialToSide = ConcurrentHashMap<String, EarbudSide>()

  private val _activeDevices = MutableStateFlow<List<VirtualHidDevice>>(emptyList())
  val activeDevices: StateFlow<List<VirtualHidDevice>> = _activeDevices.asStateFlow()

  /** Alias kept for UI compatibility — strictly reflects ONLY currently active endpoints. */
  val devices: StateFlow<List<VirtualHidDevice>> = _activeDevices.asStateFlow()

  private val _historicalCatalog = MutableStateFlow<List<VirtualHidDevice>>(emptyList())
  val historicalCatalog: StateFlow<List<VirtualHidDevice>> = _historicalCatalog.asStateFlow()

  @Volatile
  private var connectionSegmentId = 1

  @Volatile
  private var sensorSegmentId = 1

  @Synchronized
  fun startNewSegment(): Int {
    connectionSegmentId += 1
    sensorSegmentId += 1
    activeByWireId.clear()
    publish()
    return connectionSegmentId
  }

  @Synchronized
  fun invalidateActiveForPrimarySwitch(): Int {
    sensorSegmentId += 1
    activeByWireId.clear()
    publish()
    return sensorSegmentId
  }

  fun currentSegmentId(): Int = connectionSegmentId
  fun currentSensorSegmentId(): Int = sensorSegmentId

  @Synchronized
  fun registerDeviceConnect(info: DeviceConnectInfo, monotonicNs: Long): VirtualHidDevice {
    val resolvedFromSerial = if (info.side == EarbudSide.UNKNOWN && info.serialHash != null) {
      verifiedSerialToSide[info.serialHash] ?: EarbudSide.UNKNOWN
    } else {
      info.side
    }

    if (info.side != EarbudSide.UNKNOWN && info.serialHash != null) {
      verifiedSerialToSide[info.serialHash] = info.side
    }

    val device = VirtualHidDevice(
      deviceId = info.deviceId,
      rawDeviceId = info.rawDeviceId,
      rawSideBit = info.rawSideBit,
      side = resolvedFromSerial,
      locationId = info.locationId,
      serviceName = info.serviceName,
      accessoryService = info.accessoryService,
      product = info.product,
      vendorId = info.vendorId,
      productId = info.productId,
      maxReportSize = info.maxReportSize,
      serialHash = info.serialHash,
      headerSideFlag = info.headerSideFlag,
      reportDescriptorBytes = info.reportDescriptorBytes,
      parsedDescriptor = info.parsedDescriptor,
      descriptorFormat = info.descriptorFormat,
      rawPayloadPreview = info.rawPayloadPreview,
      connectionSegmentId = connectionSegmentId,
      segmentId = sensorSegmentId,
      announcedAtMonotonicNs = monotonicNs
    )

    // Wire deviceId uniquely addresses an active endpoint in this segment; replace any stale mapping.
    activeByWireId[info.deviceId] = device
    historicalEntries += device
    if (historicalEntries.size > 256) {
      historicalEntries.removeAt(0)
    }
    publish()
    return device
  }

  @Synchronized
  fun unregisterDevice(deviceId: Int) {
    activeByWireId.remove(deviceId)
    publish()
  }

  /**
   * Resolves ONLY against currently active endpoints for the exact wire deviceId.
   * Never guesses using fallback side bits or historical catalog entries from obsolete segments.
   */
  fun resolveActiveDevice(wireDeviceId: Int): VirtualHidDevice? = activeByWireId[wireDeviceId]

  fun findDevmotion6Devices(): List<VirtualHidDevice> =
    activeByWireId.values.filter { it.isDevmotion6 }

  fun findRawAccelDevices(): List<VirtualHidDevice> =
    activeByWireId.values.filter { it.isRawAccel }

  fun findRawGyroDevices(): List<VirtualHidDevice> =
    activeByWireId.values.filter { it.isRawGyro }

  @Synchronized
  fun clear() {
    activeByWireId.clear()
    historicalEntries.clear()
    verifiedSerialToSide.clear()
    publish()
  }

  private fun publish() {
    _activeDevices.value = activeByWireId.values.sortedBy { it.deviceId }
    _historicalCatalog.value = historicalEntries.toList()
  }
}

data class ResolvedEarbudIdentity(
  val activeDevice: VirtualHidDevice?,
  val side: EarbudSide,
  val source: EarbudIdentitySource,
  val sensorId: String
)

object EarbudIdentityResolver {
  fun resolveAtReception(
    registry: RemoteHidDeviceRegistry,
    subPacket: RemoteHidSubPacket
  ): ResolvedEarbudIdentity {
    val activeDev = registry.resolveActiveDevice(subPacket.deviceId)
    if (activeDev == null) {
      val src = if (subPacket.rawSideBit == 0) {
        EarbudIdentitySource.AMBIGUOUS_PRE_DEVICE_CONNECT
      } else {
        EarbudIdentitySource.AMBIGUOUS_CLEAR_SIDE_BIT
      }
      return ResolvedEarbudIdentity(
        activeDevice = null,
        side = EarbudSide.UNKNOWN,
        source = src,
        sensorId = "ap3_UNKNOWN_wire${subPacket.deviceId}"
      )
    }

    val (side, src) = when {
      activeDev.locationId != null && activeDev.side != EarbudSide.UNKNOWN ->
        activeDev.side to EarbudIdentitySource.DEVICE_CONNECT_LOCATION_ID
      activeDev.side != EarbudSide.UNKNOWN ->
        activeDev.side to EarbudIdentitySource.SERIAL_HASH_MATCH
      else ->
        EarbudSide.UNKNOWN to EarbudIdentitySource.UNRESOLVED
    }

    val sensorId = activeDev.serialHash?.let { "${side.label}_$it" }
      ?: "ap3_${side.label}_raw${activeDev.rawDeviceId}_loc${activeDev.locationId ?: "x"}"

    return ResolvedEarbudIdentity(
      activeDevice = activeDev,
      side = side,
      source = src,
      sensorId = sensorId
    )
  }
}
