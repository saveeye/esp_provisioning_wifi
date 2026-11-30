## 0.0.1

First release

## 0.0.2

Fixed podspec

## 0.0.3

More podspec fixes

## 0.0.4

Renaming

## 0.0.5

Widened permission_handler constraint to allow 12.x (`>=11.3.0 <13.0.0`). Bumped Android compileSdkVersion to 35.

## 0.0.6

Added Swift Package Manager support for iOS (CocoaPods still supported)

## 0.0.7

Widened `flutter_bloc` constraint to allow 9.x (`>=8.1.2 <10.0.0`) and `equatable` to allow 3.x (`>=2.0.5 <4.0.0`).

## 0.0.8

Every method-channel call now replies exactly once, and Wi‑Fi provisioning failures report a reason.

- `provisionWifi` fails with a `PlatformException` instead of returning `false`. Codes: `AUTH_FAILED` (wrong password), `NETWORK_NOT_FOUND`, `PROVISION_FAILED`, `SESSION_FAILED`, `CONNECT_FAILED`, `DEVICE_NOT_FOUND`, `DEVICE_DISCONNECTED`, and `DISCONNECTED_AFTER_APPLY` (the device dropped BLE after applying the Wi‑Fi config but before reporting a status; usually it joined the network, but this is not confirmed).
- Android: a failed or dropped BLE connection now replies `CONNECT_FAILED` / `DEVICE_DISCONNECTED` instead of never returning. A missing device replies `DEVICE_NOT_FOUND`, a null Wi‑Fi list replies an error, and a BLE scan that fails to start replies `SCAN_FAILED` instead of crashing. Denied Bluetooth permissions reply `PERMISSION_DENIED`. Replies are posted on the main looper and guarded against double replies. The Wi‑Fi passphrase is no longer logged.
- iOS: removed double replies (error followed by `nil`, connect errors followed by a second reply). A BLE disconnect during provisioning now completes the call; previously ESPProvision left the Wi‑Fi status poll pending forever when the device dropped BLE after joining Wi‑Fi. `getPlatformVersion` no longer crashes on missing arguments.
- Both platforms: the BLE device is disconnected after every `provisionWifi` and `scanWifiNetworks` result (success or any failure), so it advertises again and a retry after a failed attempt can find it. Previously a retry on iOS failed with "No bluetooth device found with given prefix" (ESPProvision error 27). The deliberate disconnect is not reported as `DEVICE_DISCONNECTED`.
