# Apex Ski — Scientific Multi-IMU Acquisition Instrument (Addendum v2.1)

Native Kotlin + Jetpack Compose scientific telemetry recorder for alpine skiing, combining:
1. **Pixel 8 Torso IMU & Barometer (`AndroidSensorSource`)**: Independent 11-sensor `SensorManager` acquisition preserving unmodified `SensorEvent.timestamp` (ns), callback arrival `SystemClock.elapsedRealtimeNanos()`, and full multi-component `SensorEvent.values` (including 6-component uncalibrated accel/gyro/mag and 4/5-component rotation vectors), plus raw barometer pressure in `hPa`.
2. **AirPods 3 Bluetooth Classic L2CAP `0x1001` / RemoteHID Diagnostics (`M0–M2`)**: Abstract `BluetoothTransport` + `ClassicL2capTransport`, `AapSession`, `RemoteHidEncoder`/`RemoteHidDecoder`, `RemoteHidDeviceRegistry`, and `FusedMotionDecoder` (58-byte `devmotion6` block).
3. **Synchronization, Calibration & Power-Efficient Recording**: Bracketed monotonic-to-UTC clock anchors (`clock_anchors.csv`) for offline Garmin Fenix 7 Pro FIT alignment (~1s FIT resolution), right-handed torso/boot calibration (`X=forward, Y=left, Z=up`), foreground wake-lock service, bounded I/O queue, and post-recording CSV + SHA-256 `manifest.json` + ZIP export.

## Android L2CAP / RemoteHID Compatibility Notes (Unrooted Pixel)
- **L2CAP PSM `0x1001` & MTU `2582`**: AirPods 3 expose RemoteHID virtual sensors over Classic BR/EDR L2CAP PSM `0x1001` (RTBuddy descriptor `0x00000800`) and withhold sensor announcements if RX MTU is `672` bytes instead of `>= 2582` bytes (proven on Linux via MousePods).
- **Android Platform Reality**: Unrooted Android restricts `BluetoothDevice.createL2capSocket(int)` via non-SDK hidden API enforcement and restricts public `createL2capChannel(int)` to BLE CoC PSMs (`0x0080–0x00FF`). `ClassicL2capTransport` probes these APIs explicitly and classifies exact platform blockers (`HIDDEN_API_BLOCKED`, `ANDROID_L2CAP_PSM_RESTRICTION`, `MTU_TOO_SMALL`, `PERMISSION_DENIED`) in the **Lab / BT** screen without ever injecting fake telemetry.
- **Resilience Guarantee**: Phone torso IMU & barometer acquisition remains 100% operational with 0, 1, or 2 AirPods connected.

## Offline Verification & Post-Processing
- Run JVM & Robolectric unit/replay tests: `gradle :app:testDebugUnitTest`
- Decode binary exports offline: `python3 tools/decode_raw_packets.py <session_dir>`
- Validate SHA-256 manifest & clock anchors: `python3 tools/validate_session.py <session_dir>`

## Hardware Test Protocol Status (H01–H22)
All unit and Robolectric replay tests run in the local JVM environment. Hardware tests (H01–H22 on physical Pixel 8 + AirPods 3 + Garmin Fenix 7 Pro) have **NOT** been executed in this cloud build environment and must be run on physical hardware.
