package com.example.protocol

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap

/**
 * Maintains virtual HID devices announced via DeviceConnect and resolves earbud identities
 * across connection segments and primary earbud role switches.
 */
class RemoteHidDeviceRegistry {

  private val devicesByKey = ConcurrentHashMap<String, VirtualHidDevice>()
  private val _devices = MutableStateFlow<List<VirtualHidDevice>>(emptyList())
  val devices: StateFlow<List<VirtualHidDevice>> = _devices.asStateFlow()

  private var currentSegmentId = 1

  fun startNewSegment(): Int {
    currentSegmentId += 1
    return currentSegmentId
  }

  fun currentSegmentId(): Int = currentSegmentId

  fun registerDeviceConnect(info: DeviceConnectInfo, monotonicNs: Long): VirtualHidDevice {
    val device = VirtualHidDevice(
      deviceId = info.deviceId,
      rawDeviceId = info.rawDeviceId,
      side = info.side,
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
      descriptorFormat = info.descriptorFormat,
      rawPayloadPreview = info.rawPayloadPreview,
      segmentId = currentSegmentId,
      announcedAtMonotonicNs = monotonicNs
    )
    devicesByKey["${info.deviceId}:${info.side.name}"] = device
    publish()
    return device
  }

  fun unregisterDevice(deviceId: Int) {
    devicesByKey.keys.filter { it.startsWith("$deviceId:") }.forEach { devicesByKey.remove(it) }
    publish()
  }

  fun resolveDevice(deviceId: Int, fallbackSide: EarbudSide): VirtualHidDevice? {
    return devicesByKey["$deviceId:${fallbackSide.name}"]
      ?: devicesByKey.values.firstOrNull { it.deviceId == deviceId }
      ?: devicesByKey.values.firstOrNull { it.rawDeviceId == (deviceId and 0x3F) }
  }

  fun findDevmotion6Devices(): List<VirtualHidDevice> =
    devicesByKey.values.filter { it.isDevmotion6 }

  fun findRawAccelDevices(): List<VirtualHidDevice> =
    devicesByKey.values.filter { it.isRawAccel }

  fun findRawGyroDevices(): List<VirtualHidDevice> =
    devicesByKey.values.filter { it.isRawGyro }

  fun clear() {
    devicesByKey.clear()
    publish()
  }

  private fun publish() {
    _devices.value = devicesByKey.values.sortedBy { it.deviceId }
  }
}

object EarbudIdentityResolver {
  fun resolveEffectiveSide(
    device: VirtualHidDevice?,
    subPacket: RemoteHidSubPacket,
    aapPrimarySide: EarbudSide
  ): EarbudSide {
    if (device != null && device.side != EarbudSide.UNKNOWN) {
      return device.side
    }
    if (subPacket.sideFromDeviceIdBit != EarbudSide.UNKNOWN) {
      return subPacket.sideFromDeviceIdBit
    }
    if (subPacket.sideFromHeaderFlag != EarbudSide.UNKNOWN) {
      return subPacket.sideFromHeaderFlag
    }
    return aapPrimarySide
  }
}
