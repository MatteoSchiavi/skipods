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
class RemoteHidDeviceRegistry(private val nextConnectionSegment: (() -> Int)? = null) {

  private data class Route(val wireId: Int, val sideBit: Int)

  private val activeByRoute = ConcurrentHashMap<Route, VirtualHidDevice>()
  private val ambiguousRoutes = ConcurrentHashMap.newKeySet<Route>()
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
    connectionSegmentId = nextConnectionSegment?.invoke() ?: (connectionSegmentId + 1)
    sensorSegmentId += 1
    clearActive()
    publish()
    return connectionSegmentId
  }

  @Synchronized
  fun invalidateActiveForPrimarySwitch(): Int {
    sensorSegmentId += 1
    clearActive()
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
      verifiedSerialToSide.merge(info.serialHash, info.side) { previous, announced ->
        if (previous == announced) announced else EarbudSide.UNKNOWN
      }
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

    val route = route(info.deviceId, info.headerSideFlag)
    val previous = activeByRoute[route]
    val conflictingSide = previous != null && previous.side != EarbudSide.UNKNOWN &&
      device.side != EarbudSide.UNKNOWN && previous.side != device.side
    if (conflictingSide) {
      ambiguousRoutes.add(route)
      activeByRoute.remove(route)
    } else if (route !in ambiguousRoutes && (previous == null || previous.side == EarbudSide.UNKNOWN ||
        device.side != EarbudSide.UNKNOWN)) {
      activeByRoute[route] = device
    }
    historicalEntries += device
    if (historicalEntries.size > 256) {
      historicalEntries.removeAt(0)
    }
    publish()
    return device
  }

  @Synchronized
  fun unregisterDevice(deviceId: Int, headerSideFlag: Int = 0) {
    val route = route(deviceId, headerSideFlag)
    activeByRoute.remove(route)
    ambiguousRoutes.remove(route)
    publish()
  }

  /**
   * Routes by the wire address only. The physical side comes from the current descriptor.
   */
  fun resolveActiveDevice(wireDeviceId: Int, headerSideFlag: Int = 0): VirtualHidDevice? {
    val route = route(wireDeviceId, headerSideFlag)
    return if (route in ambiguousRoutes) null else activeByRoute[route]
  }

  fun isAmbiguous(wireDeviceId: Int, headerSideFlag: Int): Boolean =
    route(wireDeviceId, headerSideFlag) in ambiguousRoutes

  private fun route(wireDeviceId: Int, headerSideFlag: Int) = Route(wireDeviceId, (headerSideFlag ushr 1) and 1)

  private fun clearActive() {
    activeByRoute.clear()
    ambiguousRoutes.clear()
  }

  fun findDevmotion6Devices(): List<VirtualHidDevice> =
    activeDevices.value.filter { it.isDevmotion6 }

  fun findRawAccelDevices(): List<VirtualHidDevice> =
    activeDevices.value.filter { it.isRawAccel }

  fun findRawGyroDevices(): List<VirtualHidDevice> =
    activeDevices.value.filter { it.isRawGyro }

  @Synchronized
  fun clear() {
    clearActive()
    historicalEntries.clear()
    verifiedSerialToSide.clear()
    publish()
  }

  private fun publish() {
    // Commands read this snapshot and validate against the exact active announcement.
    _activeDevices.value = activeByRoute.values.sortedWith(compareBy({ it.deviceId }, { it.headerSideFlag }))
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
    val activeDev = registry.resolveActiveDevice(subPacket.deviceId, subPacket.headerSideFlag)
    if (activeDev == null) {
      val src = if (registry.isAmbiguous(subPacket.deviceId, subPacket.headerSideFlag)) {
        EarbudIdentitySource.AMBIGUOUS_SHARED_ROUTE
      } else if (subPacket.rawSideBit == 0) {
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
