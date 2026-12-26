package dev.agentwechat.litetalk.miniprogram

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.WindowManager
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Android BLE Central bridge (`wx.openBluetoothAdapter`, `startBluetoothDevicesDiscovery`,
 * `createBLEConnection`, `getBLEDeviceServices`, `getBLEDeviceCharacteristics`,
 * `read/write/notifyBLECharacteristicValue`) for the Mini Program host.
 */
internal class MiniProgramBleBridge(
    private val context: Context,
    private val emitJsEvent: (eventName: String, payload: JSONObject) -> Unit,
) {
    private val appContext = context.applicationContext
    private val discovered = ConcurrentHashMap<String, JSONObject>()
    private val gattConnections = ConcurrentHashMap<String, BluetoothGatt>()
    private val disposed = AtomicBoolean(false)
    @Volatile
    private var adapterOpen = false
    @Volatile
    private var discovering = false
    private var scanCallback: ScanCallback? = null

    private fun safeEmitJsEvent(eventName: String, payload: JSONObject) {
        if (disposed.get()) return
        emitJsEvent(eventName, payload)
    }

    private fun bluetoothAdapter() =
        (appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    private fun hasScanPermission(): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
    } else {
        ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
    }

    private fun hasConnectPermission(): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    } else {
        true
    }

    fun handle(method: String, params: JSONObject): JSONObject? = when (method) {
        "openBluetoothAdapter" -> openAdapter()
        "closeBluetoothAdapter" -> closeAdapter()
        "getBluetoothAdapterState" -> adapterState()
        "startBluetoothDevicesDiscovery" -> startDiscovery()
        "stopBluetoothDevicesDiscovery" -> stopDiscovery()
        "getBluetoothDevices" -> getDevices()
        "createBLEConnection" -> createConnection(params.optString("deviceId"))
        "closeBLEConnection" -> closeConnection(params.optString("deviceId"))
        "getBLEDeviceServices" -> getServices(params.optString("deviceId"))
        "getBLEDeviceCharacteristics" -> getCharacteristics(
            params.optString("deviceId"),
            params.optString("serviceId"),
        )
        "readBLECharacteristicValue" -> readCharacteristic(
            params.optString("deviceId"),
            params.optString("serviceId"),
            params.optString("characteristicId"),
        )
        "writeBLECharacteristicValue" -> writeCharacteristic(
            params.optString("deviceId"),
            params.optString("serviceId"),
            params.optString("characteristicId"),
            params.optString("valueHex").ifBlank { params.optString("value") },
        )
        "notifyBLECharacteristicValueChange" -> notifyCharacteristic(
            params.optString("deviceId"),
            params.optString("serviceId"),
            params.optString("characteristicId"),
            params.optBoolean("state", true),
        )
        else -> null
    }

    private fun openAdapter(): JSONObject {
        val adapter = bluetoothAdapter()
            ?: return JSONObject().put("error", "openBluetoothAdapter:fail not available").put("errCode", 10001)
        if (!adapter.isEnabled) {
            return JSONObject().put("error", "openBluetoothAdapter:fail bluetooth disabled").put("errCode", 10001)
        }
        adapterOpen = true
        return JSONObject().put("errMsg", "openBluetoothAdapter:ok")
    }

    @SuppressLint("MissingPermission")
    private fun closeAdapter(): JSONObject {
        stopDiscovery()
        gattConnections.values.forEach { gatt ->
            runCatching { gatt.disconnect(); gatt.close() }
        }
        gattConnections.clear()
        discovered.clear()
        adapterOpen = false
        return JSONObject().put("errMsg", "closeBluetoothAdapter:ok")
    }

    private fun adapterState(): JSONObject {
        val available = adapterOpen && (bluetoothAdapter()?.isEnabled == true)
        return JSONObject()
            .put("available", available)
            .put("discovering", discovering)
            .put("errMsg", "getBluetoothAdapterState:ok")
    }

    @SuppressLint("MissingPermission")
    private fun startDiscovery(): JSONObject {
        if (!adapterOpen) return JSONObject().put("error", "startBluetoothDevicesDiscovery:fail not init").put("errCode", 10000)
        if (!hasScanPermission()) return JSONObject().put("error", "startBluetoothDevicesDiscovery:fail permission denied").put("errCode", 10001)
        val scanner = bluetoothAdapter()?.bluetoothLeScanner
            ?: return JSONObject().put("error", "startBluetoothDevicesDiscovery:fail scanner unavailable").put("errCode", 10001)

        if (discovering) return JSONObject().put("errMsg", "startBluetoothDevicesDiscovery:ok")
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val dev = result.device ?: return
                val addr = dev.address ?: return
                val name = runCatching {
                    if (hasConnectPermission()) dev.name else null
                }.getOrNull().orEmpty().ifBlank { result.scanRecord?.deviceName.orEmpty() }
                val entry = JSONObject().apply {
                    put("deviceId", addr)
                    put("name", name)
                    put("localName", result.scanRecord?.deviceName.orEmpty())
                    put("RSSI", result.rssi)
                }
                discovered[addr] = entry
                safeEmitJsEvent(
                    "onBluetoothDeviceFound",
                    JSONObject().put("devices", JSONArray().put(entry)),
                )
            }
        }
        scanCallback = cb
        discovering = true
        runCatching { scanner.startScan(cb) }.onFailure {
            discovering = false
            scanCallback = null
            return JSONObject().put("error", "startBluetoothDevicesDiscovery:fail ${it.message}")
        }
        return JSONObject().put("errMsg", "startBluetoothDevicesDiscovery:ok")
    }

    @SuppressLint("MissingPermission")
    private fun stopDiscovery(): JSONObject {
        val cb = scanCallback
        if (cb != null && hasScanPermission()) {
            runCatching { bluetoothAdapter()?.bluetoothLeScanner?.stopScan(cb) }
        }
        scanCallback = null
        discovering = false
        return JSONObject().put("errMsg", "stopBluetoothDevicesDiscovery:ok")
    }

    private fun getDevices(): JSONObject {
        val arr = JSONArray()
        discovered.values.forEach { arr.put(it) }
        return JSONObject()
            .put("devices", arr)
            .put("errMsg", "getBluetoothDevices:ok")
    }

    @SuppressLint("MissingPermission")
    private fun createConnection(deviceId: String): JSONObject {
        if (!adapterOpen) return JSONObject().put("error", "createBLEConnection:fail not init")
        if (!hasConnectPermission()) return JSONObject().put("error", "createBLEConnection:fail permission denied")
        val adapter = bluetoothAdapter() ?: return JSONObject().put("error", "createBLEConnection:fail unavailable")
        val remote = runCatching { adapter.getRemoteDevice(deviceId) }.getOrNull()
            ?: return JSONObject().put("error", "createBLEConnection:fail invalid deviceId")
        gattConnections.remove(deviceId)?.let { runCatching { it.close() } }
        val gatt = remote.connectGatt(
            appContext,
            false,
            object : BluetoothGattCallback() {
                override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                    val connected = newState == BluetoothProfile.STATE_CONNECTED
                    if (connected) {
                        runCatching { g.discoverServices() }
                    } else {
                        gattConnections.remove(deviceId)
                        runCatching { g.close() }
                    }
                    safeEmitJsEvent(
                        "onBLEConnectionStateChange",
                        JSONObject().put("deviceId", deviceId).put("connected", connected),
                    )
                }

                override fun onCharacteristicChanged(
                    g: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic,
                    value: ByteArray,
                ) {
                    emitCharacteristicValue(deviceId, characteristic, value)
                }

                @Suppress("DEPRECATION")
                override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
                    emitCharacteristicValue(deviceId, characteristic, characteristic.value ?: ByteArray(0))
                }

                override fun onCharacteristicRead(
                    g: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic,
                    value: ByteArray,
                    status: Int,
                ) {
                    if (status == BluetoothGatt.GATT_SUCCESS) {
                        emitCharacteristicValue(deviceId, characteristic, value)
                    }
                }

                @Suppress("DEPRECATION")
                override fun onCharacteristicRead(
                    g: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic,
                    status: Int,
                ) {
                    if (status == BluetoothGatt.GATT_SUCCESS) {
                        emitCharacteristicValue(deviceId, characteristic, characteristic.value ?: ByteArray(0))
                    }
                }
            },
        )
        if (gatt == null) return JSONObject().put("error", "createBLEConnection:fail connect failed")
        gattConnections[deviceId] = gatt
        return JSONObject().put("errMsg", "createBLEConnection:ok")
    }

    @SuppressLint("MissingPermission")
    private fun closeConnection(deviceId: String): JSONObject {
        gattConnections.remove(deviceId)?.let { gatt ->
            runCatching { gatt.disconnect(); gatt.close() }
        }
        return JSONObject().put("errMsg", "closeBLEConnection:ok")
    }

    private fun getServices(deviceId: String): JSONObject {
        val gatt = gattConnections[deviceId]
            ?: return JSONObject().put("error", "getBLEDeviceServices:fail not connected")
        val arr = JSONArray()
        gatt.services.orEmpty().forEach { svc ->
            arr.put(
                JSONObject()
                    .put("uuid", svc.uuid.toString().uppercase())
                    .put("isPrimary", svc.type == android.bluetooth.BluetoothGattService.SERVICE_TYPE_PRIMARY),
            )
        }
        return JSONObject().put("services", arr).put("errMsg", "getBLEDeviceServices:ok")
    }

    private fun getCharacteristics(deviceId: String, serviceId: String): JSONObject {
        val gatt = gattConnections[deviceId]
            ?: return JSONObject().put("error", "getBLEDeviceCharacteristics:fail not connected")
        val svc = runCatching { gatt.getService(UUID.fromString(serviceId)) }.getOrNull()
            ?: return JSONObject().put("error", "getBLEDeviceCharacteristics:fail service not found")
        val arr = JSONArray()
        svc.characteristics.orEmpty().forEach { ch ->
            val p = ch.properties
            val props = JSONObject()
                .put("read", (p and BluetoothGattCharacteristic.PROPERTY_READ) != 0)
                .put("write", (p and (BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0)
                .put("notify", (p and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0)
                .put("indicate", (p and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0)
            arr.put(JSONObject().put("uuid", ch.uuid.toString().uppercase()).put("properties", props))
        }
        return JSONObject().put("characteristics", arr).put("errMsg", "getBLEDeviceCharacteristics:ok")
    }

    @SuppressLint("MissingPermission")
    private fun readCharacteristic(deviceId: String, serviceId: String, charId: String): JSONObject {
        val ch = resolveCharacteristic(deviceId, serviceId, charId)
            ?: return JSONObject().put("error", "readBLECharacteristicValue:fail characteristic not found")
        val ok = runCatching { gattConnections[deviceId]?.readCharacteristic(ch) == true }.getOrDefault(false)
        return if (ok) JSONObject().put("errMsg", "readBLECharacteristicValue:ok")
        else JSONObject().put("error", "readBLECharacteristicValue:fail read rejected")
    }

    @SuppressLint("MissingPermission")
    private fun writeCharacteristic(deviceId: String, serviceId: String, charId: String, hex: String): JSONObject {
        val gatt = gattConnections[deviceId]
            ?: return JSONObject().put("error", "writeBLECharacteristicValue:fail not connected")
        val ch = resolveCharacteristic(deviceId, serviceId, charId)
            ?: return JSONObject().put("error", "writeBLECharacteristicValue:fail characteristic not found")
        val bytes = hexToBytes(hex)
        val ok = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeCharacteristic(ch, bytes, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) ==
                    android.bluetooth.BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                ch.value = bytes
                @Suppress("DEPRECATION")
                gatt.writeCharacteristic(ch)
            }
        }.getOrDefault(false)
        return if (ok) JSONObject().put("errMsg", "writeBLECharacteristicValue:ok")
        else JSONObject().put("error", "writeBLECharacteristicValue:fail write rejected")
    }

    @SuppressLint("MissingPermission")
    private fun notifyCharacteristic(deviceId: String, serviceId: String, charId: String, enable: Boolean): JSONObject {
        val gatt = gattConnections[deviceId]
            ?: return JSONObject().put("error", "notifyBLECharacteristicValueChange:fail not connected")
        val ch = resolveCharacteristic(deviceId, serviceId, charId)
            ?: return JSONObject().put("error", "notifyBLECharacteristicValueChange:fail characteristic not found")
        gatt.setCharacteristicNotification(ch, enable)
        val cccd = ch.getDescriptor(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"))
        if (cccd != null) {
            val value = if (enable) BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            else BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    gatt.writeDescriptor(cccd, value)
                } else {
                    @Suppress("DEPRECATION")
                    cccd.value = value
                    @Suppress("DEPRECATION")
                    gatt.writeDescriptor(cccd)
                }
            }
        }
        return JSONObject().put("errMsg", "notifyBLECharacteristicValueChange:ok")
    }

    private fun resolveCharacteristic(deviceId: String, serviceId: String, charId: String): BluetoothGattCharacteristic? {
        val gatt = gattConnections[deviceId] ?: return null
        val svc = runCatching { gatt.getService(UUID.fromString(serviceId)) }.getOrNull() ?: return null
        return runCatching { svc.getCharacteristic(UUID.fromString(charId)) }.getOrNull()
    }

    private fun emitCharacteristicValue(deviceId: String, ch: BluetoothGattCharacteristic, value: ByteArray) {
        safeEmitJsEvent(
            "onBLECharacteristicValueChange",
            JSONObject()
                .put("deviceId", deviceId)
                .put("serviceId", ch.service?.uuid?.toString()?.uppercase().orEmpty())
                .put("characteristicId", ch.uuid.toString().uppercase())
                .put("valueHex", value.joinToString("") { "%02x".format(it) }),
        )
    }

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim().removePrefix("0x").replace(" ", "")
        if (clean.isEmpty()) return ByteArray(0)
        val out = ByteArray(clean.length / 2)
        for (i in out.indices) {
            out[i] = clean.substring(i * 2, i * 2 + 2).toIntOrNull(16)?.toByte() ?: 0
        }
        return out
    }

    fun teardown() {
        disposed.set(true)
        closeAdapter()
    }
}

/**
 * Local Android device/hardware JSAPI helpers for the Mini Program host:
 * location, network type, battery status, haptics vibration, and screen control.
 */
internal object MiniProgramDeviceApis {

    @SuppressLint("MissingPermission")
    fun getLocation(context: Context): JSONObject {
        val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) {
            return JSONObject().put("error", "getLocation:fail auth deny")
        }
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            ?: return JSONObject().put("error", "getLocation:fail service unavailable")
        val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)
        val loc = providers.firstNotNullOfOrNull { p -> runCatching { lm.getLastKnownLocation(p) }.getOrNull() }
            ?: return JSONObject().put("error", "getLocation:fail location unavailable")
        return JSONObject()
            .put("latitude", loc.latitude)
            .put("longitude", loc.longitude)
            .put("speed", loc.speed.toDouble())
            .put("accuracy", loc.accuracy.toDouble())
            .put("altitude", loc.altitude)
            .put("errMsg", "getLocation:ok")
    }

    fun getNetworkType(context: Context): JSONObject {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val net = cm?.activeNetwork
        val caps = if (net != null) cm.getNetworkCapabilities(net) else null
        val type = when {
            caps == null -> "none"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "5g"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "wifi"
            else -> "unknown"
        }
        return JSONObject()
            .put("networkType", type)
            .put("errMsg", "getNetworkType:ok")
    }

    fun getBatteryInfo(context: Context): JSONObject {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val pct = if (level >= 0 && scale > 0) ((level * 100) / scale).coerceIn(0, 100) else 100
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        return JSONObject()
            .put("level", pct)
            .put("isCharging", charging)
            .put("errMsg", "getBatteryInfo:ok")
    }

    @Suppress("DEPRECATION")
    fun vibrate(context: Context, isLong: Boolean, intensity: String = "medium"): JSONObject {
        val durationMs = if (isLong) 400L else when (intensity) {
            "heavy" -> 35L
            "light" -> 12L
            else -> 22L
        }
        runCatching {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
            } else {
                context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator?.vibrate(VibrationEffect.createOneShot(durationMs, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                vibrator?.vibrate(durationMs)
            }
        }
        val name = if (isLong) "vibrateLong" else "vibrateShort"
        return JSONObject().put("errMsg", "$name:ok")
    }

    fun setKeepScreenOn(context: Context, keepOn: Boolean): JSONObject {
        val activity = context as? Activity
        activity?.runOnUiThread {
            if (keepOn) {
                activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
        return JSONObject().put("errMsg", "setKeepScreenOn:ok")
    }

    fun setScreenBrightness(context: Context, value: Float): JSONObject {
        val activity = context as? Activity
        val clamped = value.coerceIn(0.05f, 1.0f)
        activity?.runOnUiThread {
            val lp = activity.window.attributes
            lp.screenBrightness = clamped
            activity.window.attributes = lp
        }
        return JSONObject().put("errMsg", "setScreenBrightness:ok")
    }

    fun getScreenBrightness(context: Context): JSONObject {
        val activity = context as? Activity
        val current = activity?.window?.attributes?.screenBrightness?.takeIf { it > 0f } ?: 0.5f
        return JSONObject()
            .put("value", current.toDouble())
            .put("errMsg", "getScreenBrightness:ok")
    }

    /** 退出小程序时恢复屏幕常亮与亮度覆写，避免泄露到宿主页面。 */
    fun resetWindowEffects(context: Context) {
        val activity = context as? Activity ?: return
        activity.runOnUiThread {
            runCatching {
                activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                val lp = activity.window.attributes
                if (lp.screenBrightness != WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE) {
                    lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                    activity.window.attributes = lp
                }
            }
        }
    }
}
