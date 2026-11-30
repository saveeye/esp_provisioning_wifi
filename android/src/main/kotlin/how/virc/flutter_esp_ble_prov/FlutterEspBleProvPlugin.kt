package how.virc.flutter_esp_ble_prov

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothDevice
import android.bluetooth.le.ScanResult
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.app.ActivityCompat
import com.espressif.provisioning.*
import com.espressif.provisioning.listeners.BleScanListener
import com.espressif.provisioning.listeners.ProvisionListener
import com.espressif.provisioning.listeners.WiFiScanListener
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.MethodChannel.MethodCallHandler
import io.flutter.plugin.common.MethodChannel.Result
import io.flutter.plugin.common.PluginRegistry
import org.greenrobot.eventbus.EventBus
import org.greenrobot.eventbus.Subscribe
import org.greenrobot.eventbus.ThreadMode
import java.util.concurrent.atomic.AtomicBoolean


/**
 * Error codes sent to Flutter. The Wi-Fi provisioning codes are matched by saveeye_flutter_sdk,
 * so do not rename them.
 */
object ErrorCodes {
  const val MISSING_ARGUMENT = "E0"
  const val WIFI_SCAN_FAILED = "E1"
  const val BLE_SCAN_FAILED = "SCAN_FAILED"
  const val PERMISSION_DENIED = "PERMISSION_DENIED"
  const val NO_ACTIVITY = "NO_ACTIVITY"
  const val DEVICE_NOT_FOUND = "DEVICE_NOT_FOUND"
  const val CONNECT_FAILED = "CONNECT_FAILED"
  const val DEVICE_DISCONNECTED = "DEVICE_DISCONNECTED"
  const val DISCONNECTED_AFTER_APPLY = "DISCONNECTED_AFTER_APPLY"
  const val SESSION_FAILED = "SESSION_FAILED"
  const val AUTH_FAILED = "AUTH_FAILED"
  const val NETWORK_NOT_FOUND = "NETWORK_NOT_FOUND"
  const val PROVISION_FAILED = "PROVISION_FAILED"
  const val UNEXPECTED_ERROR = "UNEXPECTED_ERROR"
}


/**
 * The data required to be able to connect to an Espressif BLE device.
 *
 * @param device The BLE device from a BLE scan
 * @param scanResult The ScanResult from a BLE scan
 */
class BleConnector(val device: BluetoothDevice, scanResult: ScanResult) {

  /**
   * The service ID used when connecting
   */
  val primaryServiceUuid: String

  init {
    primaryServiceUuid = scanResult.scanRecord?.serviceUuids?.get(0)?.toString() ?: ""
  }
}


/**
 * Combined context from a method channel call from the Flutter side.
 *
 * Wraps the Flutter [Result] so that it is replied to exactly once, always on the main looper.
 * Later replies (e.g. a disconnect event after the operation already finished) are dropped.
 */
class CallContext(val call: MethodCall, private val result: Result) {

  private val logTag = "FlutterEspBleProv"
  private val replied = AtomicBoolean(false)
  private val mainHandler = Handler(Looper.getMainLooper())
  private val cleanups = mutableListOf<() -> Unit>()

  val isReplied: Boolean get() = replied.get()

  /**
   * Registers [cleanup] to run on the main looper right after the reply is sent, in registration
   * order. If the call was already replied to, the cleanup runs immediately (posted to the main
   * looper).
   */
  fun onDone(cleanup: () -> Unit) {
    val runNow = synchronized(cleanups) {
      if (replied.get()) true else {
        cleanups.add(cleanup)
        false
      }
    }
    if (runNow) mainHandler.post { runCleanup(cleanup) }
  }

  fun success(value: Any?) = reply("success") { result.success(value) }

  fun error(code: String, message: String?, details: Any? = null) =
    reply("error $code: $message") { result.error(code, message, details) }

  fun notImplemented() = reply("notImplemented") { result.notImplemented() }

  private fun reply(description: String, send: () -> Unit) {
    val toRun = synchronized(cleanups) {
      if (!replied.compareAndSet(false, true)) {
        Log.w(logTag, "${call.method}: dropping reply ($description), already replied")
        return
      }
      cleanups.toList().also { cleanups.clear() }
    }
    mainHandler.post {
      send()
      toRun.forEach { runCleanup(it) }
    }
  }

  private fun runCleanup(cleanup: () -> Unit) {
    try {
      cleanup()
    } catch (e: Exception) {
      Log.e(logTag, "${call.method}: cleanup failed $e")
    }
  }

  /**
   * Extracts an argument's value from the method call, and replies with an error if it is not
   * present.
   */
  fun arg(name: String): String? {
    val v = call.argument<String>(name)
    if (v == null) {
      error(ErrorCodes.MISSING_ARGUMENT, "Missing argument: $name", "The argument $name was not provided")
    }
    return v
  }

}


/**
 * Allows for asynchronously requesting permissions based on platform version.
 *
 * The version switch is required because Bluetooth permission requirements changed at S (31).
 */
class PermissionManager(val boss: Boss) : PluginRegistry.RequestPermissionsResultListener {

  private val requestCode = 0x4553

  /** Callbacks waiting for the outstanding permission request. Only touched on the main thread. */
  private val pending = mutableListOf<(Boolean) -> Unit>()

  /**
   * Required permissions for the current version of the SDK.
   */
  val permissions: Array<String>
    get() {
      // https://developer.android.com/guide/topics/connectivity/bluetooth/permissions
      return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
      } else {
        arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.BLUETOOTH, Manifest.permission.BLUETOOTH_ADMIN)
      }
    }

  /**
   * Check permissions are granted and request them otherwise. [fCallback] is called exactly once
   * with whether all permissions are granted.
   */
  fun ensure(activity: Activity, fCallback: (Boolean) -> Unit) {
    val toRequest = permissions.filter {
      ActivityCompat.checkSelfPermission(activity, it) != PackageManager.PERMISSION_GRANTED
    }
    if (toRequest.isEmpty()) {
      fCallback(true)
      return
    }
    val requestInFlight = pending.isNotEmpty()
    pending.add(fCallback)
    if (!requestInFlight) {
      ActivityCompat.requestPermissions(activity, toRequest.toTypedArray(), requestCode)
    }
  }

  /**
   * Called on permission request result.
   */
  override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray): Boolean {
    if (requestCode != this.requestCode) return false
    boss.d("permission result ${grantResults.toList()}")
    val granted = grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }
    val callbacks = pending.toList()
    pending.clear()
    callbacks.forEach { it(granted) }
    return true
  }
}


abstract class ActionManager(val boss: Boss) {
  abstract fun call(ctx: CallContext)
}


/**
 * Overall controller for method handling and state.
 *
 * Everything is asynchronous here, and this class handles that stuff through a series of
 * "manager" classes.
 */
class Boss {

  private val logTag = "FlutterEspBleProv"

  // Method names as called from Flutter across the channel.
  private val scanBleMethod = "scanBleDevices"
  private val scanWifiMethod = "scanWifiNetworks"
  private val provisionWifiMethod = "provisionWifi"
  private val platformVersionMethod = "getPlatformVersion"

  /**
   * The available scanned BLE devices.
   */
  val devices = mutableMapOf<String, BleConnector>()

  /**
   * The available WiFi networks for the most recently scanned BLE device.
   */
  val networks = mutableSetOf<String>()

  // Managers performing the various actions
  private val permissionManager: PermissionManager = PermissionManager(this)
  private val bleScanner: BleScanManager = BleScanManager(this)
  private val wifiScanner: WifiScanManager = WifiScanManager(this)
  private val wifiProvisioner: WifiProvisionManager = WifiProvisionManager(this)

  private lateinit var platformContext: Context
  private var platformActivity: Activity? = null

  val espManager: ESPProvisionManager get() = ESPProvisionManager.getInstance(platformContext)

  // Logging shortcuts
  fun d(msg: String) = Log.d(logTag, msg)
  fun e(msg: String) = Log.e(logTag, msg)
  fun i(msg: String) = Log.i(logTag, msg)

  fun connector(deviceName: String): BleConnector? {
    return devices[deviceName]
  }

  /**
   * Connect to a named device with proofOfPossession string, and once connected, execute
   * [onConnectCallback].
   *
   * A failed connection replies `CONNECT_FAILED` to [ctx]. If the device disconnects after the
   * connection was established and before [ctx] was replied to, [onDisconnected] is called. The
   * EventBus subscriber is removed when [ctx] is replied to, and the device is then disconnected
   * so it advertises again and a retry can find it. The subscriber is removed first so that
   * deliberate disconnect is not reported as DEVICE_DISCONNECTED.
   */
  fun connect(
    ctx: CallContext,
    conn: BleConnector,
    proofOfPossession: String,
    onDisconnected: () -> Unit,
    onConnectCallback: (ESPDevice) -> Unit
  ) {
    val esp = espManager.createESPDevice(ESPConstants.TransportType.TRANSPORT_BLE, ESPConstants.SecurityType.SECURITY_1)
    val bus = EventBus.getDefault()
    val subscriber = object {
      private var connected = false

      @Subscribe(threadMode = ThreadMode.MAIN)
      fun onEvent(event: DeviceConnectionEvent) {
        d("bus event $event ${event.eventType}")
        if (ctx.isReplied) return
        when (event.eventType) {
          ESPConstants.EVENT_DEVICE_CONNECTED -> {
            if (connected) return
            connected = true
            esp.proofOfPossession = proofOfPossession
            onConnectCallback(esp)
          }
          ESPConstants.EVENT_DEVICE_CONNECTION_FAILED -> {
            if (connected) onDisconnected()
            else ctx.error(ErrorCodes.CONNECT_FAILED, "Failed to connect to ${conn.device.address}")
          }
          ESPConstants.EVENT_DEVICE_DISCONNECTED -> {
            if (connected) onDisconnected()
            else ctx.error(ErrorCodes.CONNECT_FAILED, "Device ${conn.device.address} disconnected while connecting")
          }
        }
      }
    }
    bus.register(subscriber)
    ctx.onDone { if (bus.isRegistered(subscriber)) bus.unregister(subscriber) }
    ctx.onDone { esp.disconnectDevice() }
    esp.connectBLEDevice(conn.device, conn.primaryServiceUuid)
  }

  fun call(call: MethodCall, result: Result) {
    val ctx = CallContext(call, result)
    if (call.method == platformVersionMethod) {
      getPlatformVersion(ctx)
      return
    }
    val activity = platformActivity
    if (activity == null) {
      ctx.error(ErrorCodes.NO_ACTIVITY, "Plugin is not attached to an activity")
      return
    }
    permissionManager.ensure(activity) { granted ->
      if (!granted) {
        ctx.error(ErrorCodes.PERMISSION_DENIED, "Bluetooth permissions were not granted")
        return@ensure
      }
      try {
        when (call.method) {
          scanBleMethod -> bleScanner.call(ctx)
          scanWifiMethod -> wifiScanner.call(ctx)
          provisionWifiMethod -> wifiProvisioner.call(ctx)
          else -> ctx.notImplemented()
        }
      } catch (e: Exception) {
        e("${call.method} failed: $e")
        ctx.error(ErrorCodes.UNEXPECTED_ERROR, "${call.method} failed: ${e.message}", e.toString())
      }
    }
  }

  private fun getPlatformVersion(ctx: CallContext) {
    ctx.success("Android ${Build.VERSION.RELEASE}")
  }

  fun attachActivity(activity: Activity?) {
    platformActivity = activity
  }

  fun attachContext(context: Context) {
    platformContext = context
  }

  fun attachBinding(binding: ActivityPluginBinding) {
    binding.addRequestPermissionsResultListener(permissionManager)
  }

  fun detachBinding(binding: ActivityPluginBinding) {
    binding.removeRequestPermissionsResultListener(permissionManager)
  }
}


class BleScanManager(boss: Boss) : ActionManager(boss) {

  @SuppressLint("MissingPermission")
  override fun call(ctx: CallContext) {
    boss.d("searchBleEspDevices: start")
    val prefix = ctx.arg("prefix") ?: return

    boss.espManager.searchBleEspDevices(prefix, object : BleScanListener {
      override fun scanStartFailed() {
        boss.e("searchBleEspDevices: scanStartFailed")
        ctx.error(ErrorCodes.BLE_SCAN_FAILED, "BLE scan could not be started (is Bluetooth on?)")
      }

      override fun onPeripheralFound(device: BluetoothDevice?, scanResult: ScanResult?) {
        device ?: return
        scanResult ?: return
        val name: String = device.name ?: return
        boss.devices[name] = BleConnector(device, scanResult)
      }

      override fun scanCompleted() {
        boss.d("searchBleEspDevices: scanComplete")
        ctx.success(ArrayList<String>(boss.devices.keys))
      }

      override fun onFailure(e: java.lang.Exception?) {
        boss.e("searchBleEspDevices: onFailure $e")
        ctx.error(ErrorCodes.BLE_SCAN_FAILED, "BLE scan failed: ${e?.message}", e?.toString())
      }

    })
  }

}

class WifiScanManager(boss: Boss) : ActionManager(boss) {
  override fun call(ctx: CallContext) {
    val name = ctx.arg("deviceName") ?: return
    val proofOfPossession = ctx.arg("proofOfPossession") ?: return
    val conn = boss.connector(name)
    if (conn == null) {
      ctx.error(ErrorCodes.DEVICE_NOT_FOUND, "Device $name was not found; scan for BLE devices first")
      return
    }
    boss.d("esp connect: start")
    boss.connect(ctx, conn, proofOfPossession, onDisconnected = {
      ctx.error(ErrorCodes.DEVICE_DISCONNECTED, "Device $name disconnected during Wi-Fi scan")
    }) { esp ->
      boss.d("scanNetworks: start")
      esp.scanNetworks(object : WiFiScanListener {
        override fun onWifiListReceived(wifiList: ArrayList<WiFiAccessPoint>?) {
          if (wifiList == null) {
            boss.e("scanNetworks: null wifi list")
            ctx.error(ErrorCodes.WIFI_SCAN_FAILED, "WiFi scan failed", "Device returned no Wi-Fi list")
            return
          }
          boss.networks.clear()
          wifiList.forEach { ap -> ap.wifiName?.let { boss.networks.add(it) } }
          boss.d("scanNetworks: complete ${boss.networks}")
          ctx.success(ArrayList<String>(boss.networks))
        }

        override fun onWiFiScanFailed(e: java.lang.Exception?) {
          boss.e("scanNetworks: error $e")
          ctx.error(ErrorCodes.WIFI_SCAN_FAILED, "WiFi scan failed", "Exception details $e")
        }
      })
    }
  }
}


class WifiProvisionManager(boss: Boss) : ActionManager(boss) {
  override fun call(ctx: CallContext) {
    val ssid = ctx.arg("ssid") ?: return
    val passphrase = ctx.arg("passphrase") ?: return
    val deviceName = ctx.arg("deviceName") ?: return
    val proofOfPossession = ctx.arg("proofOfPossession") ?: return
    boss.d("provisionWifi device=$deviceName ssid=$ssid")
    val conn = boss.connector(deviceName)
    if (conn == null) {
      ctx.error(ErrorCodes.DEVICE_NOT_FOUND, "Device $deviceName was not found; scan for BLE devices first")
      return
    }

    val configApplied = AtomicBoolean(false)
    boss.connect(ctx, conn, proofOfPossession, onDisconnected = {
      if (configApplied.get()) {
        // The device dropped BLE after applying the Wi-Fi config but before it reported a status.
        // This usually means it joined the network and stopped provisioning, but it is not
        // confirmed, so report it separately.
        ctx.error(ErrorCodes.DISCONNECTED_AFTER_APPLY, "Device $deviceName disconnected after applying Wi-Fi config, before reporting status")
      } else {
        ctx.error(ErrorCodes.DEVICE_DISCONNECTED, "Device $deviceName disconnected during provisioning")
      }
    }) { esp ->
      boss.d("provision: start")
      esp.provision(ssid, passphrase, object : ProvisionListener {
        override fun createSessionFailed(e: java.lang.Exception?) {
          boss.e("wifiprovision createSessionFailed $e")
          ctx.error(ErrorCodes.SESSION_FAILED, "Could not create secure session with $deviceName (wrong proof of possession?)", e?.toString())
        }

        override fun wifiConfigSent() {
          boss.d("wifiConfigSent")
        }

        override fun wifiConfigFailed(e: java.lang.Exception?) {
          boss.e("wifiConfigFailed $e")
          ctx.error(ErrorCodes.PROVISION_FAILED, "Sending Wi-Fi config failed", e?.toString())
        }

        override fun wifiConfigApplied() {
          boss.d("wifiConfigApplied")
          configApplied.set(true)
        }

        override fun wifiConfigApplyFailed(e: java.lang.Exception?) {
          boss.e("wifiConfigApplyFailed $e")
          ctx.error(ErrorCodes.PROVISION_FAILED, "Applying Wi-Fi config failed", e?.toString())
        }

        override fun provisioningFailedFromDevice(failureReason: ESPConstants.ProvisionFailureReason?) {
          boss.e("provisioningFailedFromDevice $failureReason")
          when (failureReason) {
            ESPConstants.ProvisionFailureReason.AUTH_FAILED ->
              ctx.error(ErrorCodes.AUTH_FAILED, "Wi-Fi authentication failed for \"$ssid\" (wrong password?)", failureReason.name)
            ESPConstants.ProvisionFailureReason.NETWORK_NOT_FOUND ->
              ctx.error(ErrorCodes.NETWORK_NOT_FOUND, "Wi-Fi network \"$ssid\" was not found", failureReason.name)
            else ->
              ctx.error(ErrorCodes.PROVISION_FAILED, "Device could not join \"$ssid\"", failureReason?.name)
          }
        }

        override fun deviceProvisioningSuccess() {
          boss.d("deviceProvisioningSuccess")
          ctx.success(true)
        }

        override fun onProvisioningFailed(e: java.lang.Exception?) {
          boss.e("onProvisioningFailed $e")
          ctx.error(ErrorCodes.PROVISION_FAILED, "Provisioning failed", e?.toString())
        }

      })
    }
  }

}


/** FlutterEspBleProvPlugin */
class FlutterEspBleProvPlugin : FlutterPlugin, MethodCallHandler, ActivityAware, PluginRegistry.ActivityResultListener {

  private val logTag = "FlutterEspBleProvChannel"
  private val boss = Boss()
  private lateinit var channel: MethodChannel
  private var activityBinding: ActivityPluginBinding? = null

  override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
    Log.d(logTag, "onAttachedToEngine: $binding")
    channel = MethodChannel(binding.binaryMessenger, "flutter_esp_ble_prov")
    channel.setMethodCallHandler(this)
    boss.attachContext(binding.applicationContext)
  }

  override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
    Log.d(logTag, "onDetachedFromEngine: $binding")
    channel.setMethodCallHandler(null)
  }

  override fun onMethodCall(call: MethodCall, result: Result) {
    // Arguments are not logged: provisionWifi carries the Wi-Fi passphrase.
    Log.d(logTag, "onMethodCall: ${call.method}")
    boss.call(call, result)
  }

  override fun onAttachedToActivity(binding: ActivityPluginBinding) {
    Log.d(logTag, "onAttachedToActivity: $binding")
    init(binding)
  }

  override fun onDetachedFromActivityForConfigChanges() {
    Log.d(logTag, "onDetachedFromActivityForConfigChanges")
    activityBinding?.let { tearDown(it) }
  }

  override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) {
    Log.d(logTag, "onReattachedToActivityForConfigChanges: $binding")
    init(binding)
  }

  override fun onDetachedFromActivity() {
    Log.d(logTag, "onDetachedFromActivity")
    activityBinding?.let { tearDown(it) }
  }

  override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
    Log.d(logTag, "onActivityResult $requestCode $resultCode $data")
    return false
  }

  private fun init(binding: ActivityPluginBinding) {
    activityBinding = binding
    binding.addActivityResultListener(this)
    boss.attachBinding(binding)
    boss.attachActivity(binding.activity)
  }

  private fun tearDown(binding: ActivityPluginBinding) {
    binding.removeActivityResultListener(this)
    boss.detachBinding(binding)
    boss.attachActivity(null)
    activityBinding = null
  }
}
