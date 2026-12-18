package com.xiaoai.cam.data

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.google.gson.Gson
import com.google.gson.JsonObject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.UUID

@SuppressLint("MissingPermission")
class BleManager(
    private val context: Context,
    private val prefs: SecurePrefs
) {
    companion object {
        val SERVICE_UUID: UUID = UUID.fromString("4FAFC201-1FB5-459E-8FCC-C5C9C331914B")
        val CHAR_STATUS_UUID: UUID = UUID.fromString("4FAFC201-1FB5-459E-8FCC-C5C9C331914C")
        val CHAR_ALERT_UUID: UUID = UUID.fromString("4FAFC201-1FB5-459E-8FCC-C5C9C331914D")
        val CHAR_CMD_UUID: UUID = UUID.fromString("4FAFC201-1FB5-459E-8FCC-C5C9C331914E")
        val CHAR_AUTH_UUID: UUID = UUID.fromString("4FAFC201-1FB5-459E-8FCC-C5C9C331914F")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }

    private val gson = Gson()
    private val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val adapter: BluetoothAdapter? = btManager.adapter

    private var gatt: BluetoothGatt? = null
    private var charStatus: BluetoothGattCharacteristic? = null
    private var charAlert: BluetoothGattCharacteristic? = null
    private var charCmd: BluetoothGattCharacteristic? = null
    private var charAuth: BluetoothGattCharacteristic? = null
    private var servicesDiscoverStarted = false

    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning

    private val _devices = MutableStateFlow<List<BleDeviceFound>>(emptyList())
    val devices: StateFlow<List<BleDeviceFound>> = _devices

    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected

    private val _authed = MutableStateFlow(false)
    val authed: StateFlow<Boolean> = _authed

    private val _statusText = MutableStateFlow("未连接蓝牙")
    val statusText: StateFlow<String> = _statusText

    private val _bleStatusJson = MutableStateFlow<JsonObject?>(null)
    val bleStatusJson: StateFlow<JsonObject?> = _bleStatusJson

    private val _alerts = MutableStateFlow<List<BleAlertEvent>>(emptyList())
    val alerts: StateFlow<List<BleAlertEvent>> = _alerts

    private val foundMap = LinkedHashMap<String, BleDeviceFound>()
    private val notifyQueue = ArrayDeque<BluetoothGattCharacteristic>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var bondReceiverRegistered = false

    private val bondReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action != BluetoothDevice.ACTION_BOND_STATE_CHANGED) return
            val state = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE)
            Log.i("XiaoBle", "Bond state changed -> $state")
            if (state == BluetoothDevice.BOND_BONDED) {
                _statusText.value = "加密绑定成功，正在订阅通知并完成 HMAC 认证..."
                mainHandler.postDelayed({ startNotifyAndAuthFlow() }, 350)
            }
        }
    }

    fun retryAuth() {
        Log.i("XiaoBle", "Manual retryAuth triggered")
        _statusText.value = "正在重新发起 HMAC 认证..."
        startNotifyAndAuthFlow()
    }

    private fun startNotifyAndAuthFlow() {
        val g = gatt ?: return
        notifyQueue.clear()
        charAuth?.let { notifyQueue.addLast(it) }
        charStatus?.let { notifyQueue.addLast(it) }
        charAlert?.let { notifyQueue.addLast(it) }
        enableNextNotification(g)
    }

    private val scanCb = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val dev = result.device ?: return
            val name = dev.name ?: result.scanRecord?.deviceName ?: ""
            val hasSvc = result.scanRecord?.serviceUuids?.any { it.uuid == SERVICE_UUID } == true
            if (hasSvc || name.contains("XIAO", ignoreCase = true) || name.contains("AI-Cam", ignoreCase = true)) {
                foundMap[dev.address] = BleDeviceFound(
                    name = name.ifBlank { "XIAO-AI-Cam" },
                    address = dev.address,
                    rssi = result.rssi
                )
                _devices.value = foundMap.values.sortedByDescending { it.rssi }
            }
        }
    }

    fun startScan() {
        val scanner = adapter?.bluetoothLeScanner
        if (scanner == null) {
            _statusText.value = "请先打开手机蓝牙"
            return
        }
        try {
            foundMap.clear()
            _devices.value = emptyList()
            _scanning.value = true
            _statusText.value = "正在扫描 XIAO-AI-Cam..."
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build()
            scanner.startScan(null, settings, scanCb)
        } catch (_: SecurityException) {
            _scanning.value = false
            _statusText.value = "请先授予「附近设备 / 蓝牙」权限后再扫描"
        }
    }

    fun stopScan() {
        if (!_scanning.value) return
        try {
            adapter?.bluetoothLeScanner?.stopScan(scanCb)
        } catch (_: Exception) {}
        _scanning.value = false
    }

    fun connect(address: String, autoConnect: Boolean = false) {
        stopScan()
        disconnect()
        val dev = adapter?.getRemoteDevice(address) ?: return
        prefs.lastBleAddress = address
        if (!bondReceiverRegistered) {
            val filter = IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(bondReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                context.registerReceiver(bondReceiver, filter)
            }
            bondReceiverRegistered = true
        }
        _statusText.value = if (autoConnect) "正在自动重连上次设备..." else "正在连接并建立加密配对..."
        gatt = dev.connectGatt(context, autoConnect, gattCb, BluetoothDevice.TRANSPORT_LE)
    }

    fun autoReconnectIfKnown(): Boolean {
        val addr = prefs.lastBleAddress
        if (addr.isBlank() || _connected.value || gatt != null) return false
        return try {
            connect(addr, autoConnect = true)
            true
        } catch (_: SecurityException) {
            false
        }
    }

    fun disconnect() {
        if (bondReceiverRegistered) {
            try { context.unregisterReceiver(bondReceiver) } catch (_: Exception) {}
            bondReceiverRegistered = false
        }
        try {
            gatt?.disconnect()
            gatt?.close()
        } catch (_: Exception) {}
        gatt = null
        _connected.value = false
        _authed.value = false
        _statusText.value = "蓝牙已断开"
    }

    private fun enableNextNotification(g: BluetoothGatt) {
        val ch = notifyQueue.removeFirstOrNull()
        if (ch == null) {
            Log.i("XiaoBle", "All CCCDs enabled -> reading Auth nonce")
            charAuth?.let {
                val ok = g.readCharacteristic(it)
                Log.i("XiaoBle", "readCharacteristic(charAuth) -> $ok")
            }
            return
        }
        g.setCharacteristicNotification(ch, true)
        val desc = ch.getDescriptor(CCCD_UUID)
        if (desc != null) {
            val res = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeDescriptor(desc, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                desc.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION")
                g.writeDescriptor(desc)
            }
            Log.i("XiaoBle", "writeDescriptor(${ch.uuid}) -> $res")
            if (!res) {
                mainHandler.postDelayed({ enableNextNotification(g) }, 250)
            }
        } else {
            enableNextNotification(g)
        }
    }

    private val gattCb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            Log.i("XiaoBle", "onConnectionStateChange status=$status newState=$newState")
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                _connected.value = true
                servicesDiscoverStarted = false
                _statusText.value = "已连蓝牙，正在协商 MTU 与服务..."
                val mtuOk = try { g.requestMtu(247) } catch (_: Exception) { false }
                // Android 14/HyperOS often skips onMtuChanged on bonded reconnect -> fallback after 1.5s!
                mainHandler.postDelayed({
                    if (_connected.value && !servicesDiscoverStarted) {
                        servicesDiscoverStarted = true
                        Log.i("XiaoBle", "MTU fallback -> calling discoverServices() directly")
                        try { g.discoverServices() } catch (_: Exception) {}
                    }
                }, if (mtuOk) 1500L else 250L)
            } else {
                _connected.value = false
                _authed.value = false
                servicesDiscoverStarted = false
                _statusText.value = "蓝牙已断开 (status=$status)"
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            Log.i("XiaoBle", "onMtuChanged mtu=$mtu status=$status")
            if (!servicesDiscoverStarted) {
                servicesDiscoverStarted = true
                g.discoverServices()
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            Log.i("XiaoBle", "onServicesDiscovered status=$status")
            val svc = g.getService(SERVICE_UUID)
            if (svc == null) {
                _statusText.value = "未发现 XIAO-AI-Cam 服务"
                return
            }
            charStatus = svc.getCharacteristic(CHAR_STATUS_UUID)
            charAlert = svc.getCharacteristic(CHAR_ALERT_UUID)
            charCmd = svc.getCharacteristic(CHAR_CMD_UUID)
            charAuth = svc.getCharacteristic(CHAR_AUTH_UUID)

            _statusText.value = "正在校验 Passkey 与 HMAC 认证..."
            startNotifyAndAuthFlow()
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            Log.i("XiaoBle", "onDescriptorWrite ${descriptor.characteristic.uuid} status=$status")
            enableNextNotification(g)
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            Log.i("XiaoBle", "onCharacteristicWrite ${c.uuid} status=$status")
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            Log.i("XiaoBle", "onCharacteristicRead(old) ${c.uuid} status=$status len=${c.value?.size}")
            if (status == BluetoothGatt.GATT_SUCCESS) {
                handleCharPayload(c.uuid, c.value ?: return)
            }
        }

        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            Log.i("XiaoBle", "onCharacteristicRead ${c.uuid} status=$status len=${value.size}")
            if (status == BluetoothGatt.GATT_SUCCESS) {
                handleCharPayload(c.uuid, value)
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            handleCharPayload(c.uuid, c.value ?: return)
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            Log.i("XiaoBle", "onCharacteristicChanged ${c.uuid} len=${value.size}")
            handleCharPayload(c.uuid, value)
        }
    }

    private fun handleCharPayload(uuid: UUID, bytes: ByteArray) {
        val text = String(bytes, Charsets.UTF_8)
        Log.i("XiaoBle", "Payload[$uuid]: $text")
        try {
            val obj = gson.fromJson(text, JsonObject::class.java) ?: return
            when (uuid) {
                CHAR_AUTH_UUID -> {
                    if (obj.has("nonce")) {
                        val nonce = obj.get("nonce").asString
                        val mac = CryptoUtils.hmacSha256Hex(prefs.authSecret, nonce)
                        val epoch = System.currentTimeMillis() / 1000L
                        sendRawJson("""{"cmd":"auth_login","nonce":"$nonce","hmac":"$mac","epoch":$epoch}""")
                    } else if (obj.has("ok")) {
                        val ok = obj.get("ok").asBoolean
                        _authed.value = ok
                        if (ok) {
                            val tok = obj.get("token")?.asString ?: ""
                            if (tok.isNotBlank()) prefs.sessionToken = tok
                            val ip = obj.get("ip")?.asString ?: ""
                            val wifiOn = obj.get("wifi")?.asBoolean ?: false
                            if (ip.isNotBlank()) prefs.deviceIp = ip
                            if (!wifiOn) {
                                // App connected -> automatically wake Wi-Fi and keep it awake while BLE stays connected
                                mainHandler.postDelayed({ wakeWifi(true) }, 350)
                                _statusText.value = "蓝牙已认证 · 正在自动唤醒 Wi-Fi（连接期间不休眠）..."
                            } else {
                                _statusText.value = "蓝牙已认证 · Wi-Fi 常亮: $ip"
                            }
                        } else {
                            val locked = obj.get("lockedSec")?.asInt ?: 0
                            _statusText.value = if (locked > 0) "口令错误过多，锁定 ${locked}s" else "蓝牙认证失败，请核对口令"
                        }
                    }
                }
                CHAR_STATUS_UUID -> {
                    _bleStatusJson.value = obj
                    val ip = obj.get("ip")?.asString ?: ""
                    val wifiOn = obj.get("wifi")?.asBoolean ?: false
                    if (ip.isNotBlank()) prefs.deviceIp = ip
                    if (_authed.value) {
                        _statusText.value = if (wifiOn && ip.isNotBlank()) "蓝牙已认证 · Wi-Fi 常亮: $ip" else "蓝牙已认证 · Wi-Fi 待唤醒"
                    }
                }
                CHAR_ALERT_UUID -> {
                    val ev = gson.fromJson(obj, BleAlertEvent::class.java)
                    _alerts.value = (listOf(ev) + _alerts.value).take(30)
                }
            }
        } catch (_: Exception) {}
    }

    private fun sendRawJson(json: String) {
        val g = gatt ?: return
        val ch = charCmd ?: return
        val data = json.toByteArray(Charsets.UTF_8)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeCharacteristic(ch, data, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
        } else {
            @Suppress("DEPRECATION")
            ch.value = data
            @Suppress("DEPRECATION")
            g.writeCharacteristic(ch)
        }
    }

    fun wakeWifi(allowApFallback: Boolean = true) =
        sendRawJson("""{"cmd":"wifi_wake","ap":$allowApFallback}""")

    fun sleepWifi() = sendRawJson("""{"cmd":"wifi_sleep"}""")

    /**
     * Requests low-power BLE connection interval during live Wi-Fi video streaming so BLE
     * stops preempting the ESP32-S3's shared 2.4 GHz radio every ~30 ms.
     */
    fun setStreamingLowPower(lowPower: Boolean) {
        val g = gatt ?: return
        if (!_connected.value) return
        try {
            val prio = if (lowPower) {
                BluetoothGatt.CONNECTION_PRIORITY_LOW_POWER
            } else {
                BluetoothGatt.CONNECTION_PRIORITY_BALANCED
            }
            val ok = g.requestConnectionPriority(prio)
            Log.i("XiaoBle", "requestConnectionPriority(lowPower=$lowPower) -> $ok")
        } catch (_: Exception) {}
    }

    fun provisionWifi(ssid: String, pass: String) {
        val obj = JsonObject().apply {
            addProperty("cmd", "wifi_set")
            addProperty("ssid", ssid)
            addProperty("pass", pass)
        }
        sendRawJson(gson.toJson(obj))
    }

    fun setScene(scene: String) = sendRawJson("""{"cmd":"scene","val":"$scene"}""")
    fun setPowerMode(mode: String) = sendRawJson("""{"cmd":"power","val":"$mode"}""")
    fun triggerSnap() = sendRawJson("""{"cmd":"snap"}""")
    fun setRecording(on: Boolean) = sendRawJson("""{"cmd":"rec","on":$on}""")
    fun triggerTestAlert() = sendRawJson("""{"cmd":"test_alert"}""")
    fun syncTime() = sendRawJson("""{"cmd":"sync_time","epoch":${System.currentTimeMillis() / 1000L}}""")
    fun enterDeepSleep(sec: Int) = sendRawJson("""{"cmd":"sleep_now","sec":$sec}""")
}
