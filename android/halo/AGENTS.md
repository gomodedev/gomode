# Halo SDK

Kotlin/Android SDK for Brilliant Halo (and Frame) smart glasses over Bluetooth LE.
Mirrors the [Brilliant SDK](https://github.com/brilliantlabsAR/brilliant_sdk) in native
Kotlin using `android.bluetooth.le`. BLE protocol constants and wire-format details live in
`HaloProtocol`, `HaloDevice`, and the typed message classes, so the SDK code is the reference.

## Architecture

```
Host App
  └── com.fghbuild.halo.msg  —  typed messages (sprites, text, camera, IMU, photos, clicks, taps, audio)
      └── com.fghbuild.halo.ble  —  BLE transport (connect, MTU-aware chunking, Lua REPL)
          └── Android Bluetooth LE
              └── Halo device (Lua VM + frame.* API)
```

## Module

Gradle module `:halo-sdk` at `android/halo/`. See the host dependency declaration in
[the Android app build file](../gomode/build.gradle.kts). The module's test fixtures hold
`FakeHaloTransport`, fake glasses for hosts' unit and instrumented tests.

## Design Decisions

**`Channel` for test notifications.** `HaloDevice` collects its notification flow once and
shares each notification with the readers subscribed when it arrives. Give each test device its
own `Channel.UNLIMITED`, answer a write from `writeSink`, and subscribe a stream test's reader
before sending.

**`open` class with protected overridable methods.** `BluetoothGatt` has no settable
callback. Tests subclass `HaloConnection` and override `connectGatt()`, `createHaloDevice()`,
`wireWriteSink()`, and `onMtuNegotiated()` to inject test doubles.

## Test Strategy

| Layer | Approach |
|-------|----------|
| Pure logic (`HaloServiceDiscovery`, bit packing, Rx parsers) | JVM unit tests with Robolectric |
| Flow-based logic (`HaloDevice` send/receive) | JVM unit tests, `Channel`-backed notification flow |
| GATT integration (`HaloConnection` lifecycle) | Subclass-override tests |
| Actual BLE I/O | Deferred until real device (instrumented tests) |

## Firmware and codec scope

- Audio transport supports PCM or pre-encoded LC3 frames. Native LC3 encode/decode is left to apps
  that bundle `liblc3`.
- OTA/SMP UUIDs are exposed for discovery. Firmware transfer is intentionally not part of this app SDK.
