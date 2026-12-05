# Apex Ski — Scientific Multi-IMU Recorder

Native Kotlin + Jetpack Compose scientific telemetry recorder for alpine skiing, combining:
1. **Pixel 8 Torso IMU & Barometer (`AndroidSensorSource`)**: Independent 11-sensor `SensorManager` acquisition preserving unmodified `SensorEvent.timestamp` (ns), callback arrival `SystemClock.elapsedRealtimeNanos()`, and full multi-component `SensorEvent.values` (including 6-component uncalibrated accel/gyro/mag and 4/5-component rotation vectors), plus raw barometer pressure in `hPa`.
2. **AirPods 3 Bluetooth Classic L2CAP `0x1001` / RemoteHID Diagnostics (`M0–M2`)**: Abstract `BluetoothTransport` + `ClassicL2capTransport`, `AapSession`, `RemoteHidEncoder`/`RemoteHidDecoder`, `RemoteHidDeviceRegistry`, and `FusedMotionDecoder` (58-byte `devmotion6` block).
3. **Synchronization, Calibration & Power-Efficient Recording**: Bracketed monotonic-to-UTC clock anchors (`clock_anchors.csv`) for offline Garmin Fenix 7 Pro FIT alignment (~1s FIT resolution), right-handed torso/boot calibration (`X=forward, Y=left, Z=up`), foreground wake-lock service, bounded I/O queue, and post-recording CSV + SHA-256 `manifest.json` + ZIP export.

## Android L2CAP / RemoteHID Compatibility Notes (Unrooted Pixel)
- **L2CAP PSM `0x1001` & MTU `2582`**: AirPods 3 expose RemoteHID virtual sensors over Classic BR/EDR L2CAP PSM `0x1001` (RTBuddy descriptor `0x00000800`) and withhold sensor announcements if RX MTU is `672` bytes instead of `>= 2582` bytes (proven on Linux via MousePods).
- **Android Platform Reality**: Unrooted Android restricts `BluetoothDevice.createL2capSocket(int)` via non-SDK hidden API enforcement and restricts public `createL2capChannel(int)` to BLE CoC PSMs (`0x0080–0x00FF`). `ClassicL2capTransport` probes these APIs explicitly and classifies exact platform blockers (`HIDDEN_API_BLOCKED`, `ANDROID_L2CAP_PSM_RESTRICTION`, `MTU_TOO_SMALL`, `PERMISSION_DENIED`) in the **Lab / BT** screen without ever injecting fake telemetry.
- The phone IMU and barometer use a separate acquisition path. Bluetooth failures can leave gaps in the AirPods recordings while the phone continues.

## Offline Verification & Post-Processing
- Run JVM and Robolectric tests with `./gradlew :app:testDebugUnitTest :app:assembleDebug`.
- Decode Bluetooth records from an unpacked dataset with `python3 tools/decode_raw_packets.py <session_dir>`.
- Run `python3 tools/validate_session.py <session_dir_or_zip>` to check the manifest, binary record boundaries, raw/frame references, CSV counts and references, and session clock anchors.

## Recording on the Pixel

- Use **Prova fused 50 Hz** and **Prova fused 100 Hz** in **BT & Lab**. The report shows observed rate and gaps per source. It leaves the tested profile active for a subsequent recording.
- Record a stationary interval after mounting and use **Supporto riposizionato** if you move a sensor. The stationary-window file contains candidates with monotonic bounds. Original sensor values remain in the binary streams.
- Use **Pausa pranzo** to suspend sensor capture within the current session and **Riprendi acquisizione** after recharging. The events and clock anchors preserve the elapsed time across the pause.
- Use the **ZIP binario** option for an export without CSV generation, or **Export CSV+ZIP** for both formats. After an interrupted run, the checkpoint identifies the lengths of sensor files synced to storage.

One right AirPod and the Pixel were verified in the original short capture. Qualification of 2.4.0 still needs a physical screen-off export, disconnect/reconnect, left/right independence, Garmin notification forwarding, and an endurance run.
