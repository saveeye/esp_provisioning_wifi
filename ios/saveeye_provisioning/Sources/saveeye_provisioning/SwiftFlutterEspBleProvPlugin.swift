import Flutter
import UIKit
import CoreBluetooth
import ESPProvision

public class SwiftFlutterEspBleProvPlugin: NSObject, FlutterPlugin {
    private let SCAN_BLE_DEVICES = "scanBleDevices"
    private let SCAN_WIFI_NETWORKS = "scanWifiNetworks"
    private let PROVISION_WIFI = "provisionWifi"
    private let PLATFORM_VERSION = "getPlatformVersion"

    public static func register(with registrar: FlutterPluginRegistrar) {
        let channel = FlutterMethodChannel(name: "flutter_esp_ble_prov", binaryMessenger: registrar.messenger())
        let instance = SwiftFlutterEspBleProvPlugin()
        registrar.addMethodCallDelegate(instance, channel: channel)
    }

    public func handle(_ call: FlutterMethodCall, result: @escaping FlutterResult) {
        let reply = ReplyOnce(method: call.method, result: result)
        let arguments = call.arguments as? [String: Any] ?? [:]

        func arg(_ name: String) -> String? {
            guard let value = arguments[name] as? String else {
                reply(FlutterError(code: ErrorCode.missingArgument, message: "Missing argument: \(name)", details: "The argument \(name) was not provided"))
                return nil
            }
            return value
        }

        switch call.method {
        case SCAN_BLE_DEVICES:
            guard let prefix = arg("prefix") else { return }
            BLEProvisionService(reply: reply).searchDevices(prefix: prefix)
        case SCAN_WIFI_NETWORKS:
            guard let deviceName = arg("deviceName"),
                  let proofOfPossession = arg("proofOfPossession") else { return }
            BLEProvisionService(reply: reply).scanWifiNetworks(deviceName: deviceName, proofOfPossession: proofOfPossession)
        case PROVISION_WIFI:
            guard let deviceName = arg("deviceName"),
                  let proofOfPossession = arg("proofOfPossession"),
                  let ssid = arg("ssid"),
                  let passphrase = arg("passphrase") else { return }
            BLEProvisionService(reply: reply).provision(
                deviceName: deviceName,
                proofOfPossession: proofOfPossession,
                ssid: ssid,
                passphrase: passphrase
            )
        case PLATFORM_VERSION:
            reply("iOS " + UIDevice.current.systemVersion)
        default:
            reply(FlutterMethodNotImplemented)
        }
    }

}

/// Error codes sent to Flutter. The Wi-Fi provisioning codes are matched by saveeye_flutter_sdk,
/// so do not rename them.
enum ErrorCode {
    static let missingArgument = "E0"
    static let deviceNotFound = "DEVICE_NOT_FOUND"
    static let connectFailed = "CONNECT_FAILED"
    static let deviceDisconnected = "DEVICE_DISCONNECTED"
    static let disconnectedAfterApply = "DISCONNECTED_AFTER_APPLY"
    static let sessionFailed = "SESSION_FAILED"
    static let authFailed = "AUTH_FAILED"
    static let networkNotFound = "NETWORK_NOT_FOUND"
    static let provisionFailed = "PROVISION_FAILED"
}

/// Wraps a `FlutterResult` so it is called at most once, always on the main thread.
final class ReplyOnce {
    private let method: String
    private var result: FlutterResult?
    private let lock = NSLock()

    init(method: String, result: @escaping FlutterResult) {
        self.method = method
        self.result = result
    }

    var isDone: Bool {
        lock.lock()
        defer { lock.unlock() }
        return result == nil
    }

    func callAsFunction(_ value: Any?) {
        lock.lock()
        let pending = result
        result = nil
        lock.unlock()

        guard let pending = pending else {
            NSLog("[saveeye_provisioning] \(method): dropping reply \(String(describing: value)), already replied")
            return
        }
        if Thread.isMainThread {
            pending(value)
        } else {
            DispatchQueue.main.async { pending(value) }
        }
    }
}

/// One instance per method call. It keeps itself alive through the ESPProvision closures and the
/// `bleDelegate` reference until it has replied.
private final class BLEProvisionService: ESPBLEDelegate {
    private enum Phase {
        case connecting
        case connected
        case configApplied
    }

    private let reply: ReplyOnce
    private var device: ESPDevice?
    private var phase: Phase = .connecting
    private var operation = ""

    init(reply: ReplyOnce) {
        self.reply = reply
    }

    /// Replies to Flutter (once), then disconnects the device so it advertises again and a retry
    /// can find it. The delegate is cleared first so the deliberate disconnect is not reported as
    /// DEVICE_DISCONNECTED, and so this object can be released.
    private func finish(_ value: Any?) {
        reply(value)
        guard let device = device else { return }
        self.device = nil
        device.bleDelegate = nil
        device.disconnect()
    }

    func searchDevices(prefix: String) {
        ESPProvisionManager.shared.searchESPDevices(devicePrefix: prefix, transport: .ble, security: .secure) { deviceList, error in
            if let error = error {
                self.finish(ESPErrorHandler.flutterError(error))
                return
            }
            self.finish(deviceList?.map { $0.name } ?? [])
        }
    }

    func scanWifiNetworks(deviceName: String, proofOfPossession: String) {
        operation = "Wi-Fi scan"
        connect(deviceName: deviceName, proofOfPossession: proofOfPossession) { device in
            device.scanWifiList { wifiList, error in
                if let error = error {
                    NSLog("Error scanning wifi networks, deviceName: \(deviceName) ")
                    self.finish(ESPErrorHandler.flutterError(error))
                } else {
                    self.finish(wifiList?.map { $0.ssid } ?? [])
                }
            }
        }
    }

    func provision(deviceName: String, proofOfPossession: String, ssid: String, passphrase: String) {
        operation = "provisioning"
        connect(deviceName: deviceName, proofOfPossession: proofOfPossession) { device in
            device.provision(ssid: ssid, passPhrase: passphrase) { status in
                switch status {
                case .success:
                    NSLog("Success provisioning device. ssid: \(ssid), deviceName: \(deviceName) ")
                    self.finish(true)
                case .configApplied:
                    NSLog("Wifi config applied device. ssid: \(ssid), deviceName: \(deviceName) ")
                    self.phase = .configApplied
                case let .failure(error):
                    NSLog("Failed to provision device. ssid: \(ssid), deviceName: \(deviceName), error: \(error.description)")
                    self.finish(self.provisionError(error, ssid: ssid))
                }
            }
        }
    }

    private func provisionError(_ error: ESPProvisionError, ssid: String) -> FlutterError {
        switch error {
        case .wifiStatusAuthenticationError:
            return FlutterError(code: ErrorCode.authFailed, message: "Wi-Fi authentication failed for \"\(ssid)\" (wrong password?)", details: error.description)
        case .wifiStatusNetworkNotFound:
            return FlutterError(code: ErrorCode.networkNotFound, message: "Wi-Fi network \"\(ssid)\" was not found", details: error.description)
        case .sessionError:
            return FlutterError(code: ErrorCode.sessionFailed, message: "Secure session with the device is not established", details: error.description)
        case let .wifiStatusError(underlying):
            // Only produced by the Wi-Fi status poll, which runs after the config was applied: the
            // device stopped answering over BLE before it reported a result.
            return FlutterError(code: ErrorCode.disconnectedAfterApply, message: "Lost contact with the device after applying Wi-Fi config, before it reported a status", details: underlying.localizedDescription)
        default:
            return FlutterError(code: ErrorCode.provisionFailed, message: "Device could not join \"\(ssid)\"", details: error.description)
        }
    }

    private func connect(deviceName: String, proofOfPossession: String, completionHandler: @escaping (ESPDevice) -> Void) {
        ESPProvisionManager.shared.createESPDevice(deviceName: deviceName, transport: .ble, security: .secure, proofOfPossession: proofOfPossession) { espDevice, error in
            if let error = error {
                self.finish(FlutterError(code: ErrorCode.deviceNotFound, message: "Device \(deviceName) was not found: \(error.description)", details: error.code))
                return
            }
            guard let espDevice = espDevice else {
                self.finish(FlutterError(code: ErrorCode.deviceNotFound, message: "Device \(deviceName) was not found", details: nil))
                return
            }
            self.device = espDevice
            espDevice.bleDelegate = self

            func handleStatus(_ status: ESPSessionStatus) {
                switch status {
                case .connected:
                    // The connect handler can fire again (e.g. on reconnect); only start once.
                    guard self.phase == .connecting, !self.reply.isDone else { return }
                    self.phase = .connected
                    completionHandler(espDevice)
                case let .failedToConnect(error):
                    let code = self.phase == .connecting ? ErrorCode.connectFailed : ErrorCode.deviceDisconnected
                    self.finish(FlutterError(code: code, message: error.description, details: error.code))
                case .disconnected:
                    self.handleDisconnect(error: nil)
                }
            }

            espDevice.connect { status in
                // Keep all phase bookkeeping on the main thread.
                if Thread.isMainThread {
                    handleStatus(status)
                } else {
                    DispatchQueue.main.async { handleStatus(status) }
                }
            }
        }
    }

    /// Called when BLE drops. ESPProvision does not fail an in-flight request when the peripheral
    /// disconnects, so without this the pending Wi-Fi status poll (and the Flutter call) would
    /// never complete.
    private func handleDisconnect(error: Error?) {
        let details = error?.localizedDescription
        switch phase {
        case .connecting:
            finish(FlutterError(code: ErrorCode.connectFailed, message: "Device disconnected while connecting", details: details))
        case .connected:
            finish(FlutterError(code: ErrorCode.deviceDisconnected, message: "Device disconnected during \(operation)", details: details))
        case .configApplied:
            // Typical when the device joined Wi-Fi and shut down BLE provisioning before the status
            // poll answered. Likely success, but not confirmed by the device.
            finish(FlutterError(code: ErrorCode.disconnectedAfterApply, message: "Device disconnected after applying Wi-Fi config, before reporting status", details: details))
        }
    }

    // MARK: ESPBLEDelegate

    func peripheralConnected() {}

    func peripheralDisconnected(peripheral: CBPeripheral, error: Error?) {
        NSLog("Peripheral disconnected: \(peripheral.identifier) \(String(describing: error))")
        DispatchQueue.main.async { self.handleDisconnect(error: error) }
    }

    func peripheralFailedToConnect(peripheral: CBPeripheral?, error: Error?) {
        NSLog("Peripheral failed to connect: \(String(describing: error))")
        DispatchQueue.main.async {
            if self.phase == .connecting {
                self.finish(FlutterError(code: ErrorCode.connectFailed, message: "Failed to connect to device", details: error?.localizedDescription))
            } else {
                self.handleDisconnect(error: error)
            }
        }
    }
}

private enum ESPErrorHandler {
    static func flutterError(_ error: ESPError) -> FlutterError {
        return FlutterError(code: String(error.code), message: error.description, details: nil)
    }
}
