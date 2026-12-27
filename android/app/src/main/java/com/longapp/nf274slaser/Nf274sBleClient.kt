package com.longapp.nf274slaser

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanRecord
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class ScannedLaserDevice(
    val name: String,
    val address: String,
    val rssi: Int,
    val isLaserMatch: Boolean = true
)

enum class MeasureMode {
    IDLE,
    SINGLE_SHOT,
    CONTINUOUS,
    STOPPING
}

@SuppressLint("MissingPermission")
class Nf274sBleClient(
    private val context: Context,
    private val onDistanceMm: (Int) -> Unit,
    private val onMessage: (String) -> Unit
) {
    private val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val adapter: BluetoothAdapter? get() = btManager.adapter
    private val handler = Handler(Looper.getMainLooper())

    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private var scanning = false
    private var lastPhysMm = -1
    private var lastPhysTs = 0L

    // Preserves real ScanResult.device instances (with Random/Public BLE address type for Qualcomm/Xiaomi chips)
    private val discoveredDevices = LinkedHashMap<String, BluetoothDevice>()
    private val allSeenDevices = LinkedHashMap<String, ScannedLaserDevice>()
    private val seenMacsForCount = HashSet<String>()

    private var stopScanRunnable: Runnable? = null
    private var pendingConnectRunnable: Runnable? = null
    private var connectTimeoutRunnable: Runnable? = null
    private var pendingReconnectTargetMac: String? = null
    private var currentTargetAddress: String? = null
    private var retryCount = 0
    private val maxRetries = 2

    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    private val _deviceName = MutableStateFlow("")
    val deviceName: StateFlow<String> = _deviceName.asStateFlow()

    private val _statusText = MutableStateFlow("Chưa kết nối thước NF-274S")
    val statusText: StateFlow<String> = _statusText.asStateFlow()

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    private val _scannedDevices = MutableStateFlow<List<ScannedLaserDevice>>(emptyList())
    val scannedDevices: StateFlow<List<ScannedLaserDevice>> = _scannedDevices.asStateFlow()

    private val _showAllBle = MutableStateFlow(false)
    val showAllBle: StateFlow<Boolean> = _showAllBle.asStateFlow()

    private val _totalBleSeen = MutableStateFlow(0)
    val totalBleSeen: StateFlow<Int> = _totalBleSeen.asStateFlow()

    // Raw S1, S0 status bytes from 13-byte CC 33 82 frames:
    //   S0 bit 6 (0x40): 1 = Rear (ĐUÔI THƯỚC), 0 = Front (ĐẦU THƯỚC)
    //   S0 bit 3 (0x08): 1 = Laser ON, 0 = Laser OFF
    private val _statusS1 = MutableStateFlow<Int?>(null)
    val statusS1: StateFlow<Int?> = _statusS1.asStateFlow()

    private val _statusS0 = MutableStateFlow<Int?>(null)
    val statusS0: StateFlow<Int?> = _statusS0.asStateFlow()

    private val _measureMode = MutableStateFlow(MeasureMode.IDLE)
    val measureMode: StateFlow<MeasureMode> = _measureMode.asStateFlow()

    private val _continuousMode = MutableStateFlow(false)
    val continuousMode: StateFlow<Boolean> = _continuousMode.asStateFlow()

    private val _singleShotBusy = MutableStateFlow(false)
    val singleShotBusy: StateFlow<Boolean> = _singleShotBusy.asStateFlow()

    private val _liveMm = MutableStateFlow<Int?>(null)
    val liveMm: StateFlow<Int?> = _liveMm.asStateFlow()

    private val _laserOn = MutableStateFlow(false)
    val laserOn: StateFlow<Boolean> = _laserOn.asStateFlow()

    // === Serialized GATT Write Queue (prevents Android silent-drop on back-to-back writes) ===
    private val txQueue = ArrayDeque<ByteArray>()
    private var writeInFlight = false
    private var pendingAfterDrain: (() -> Unit)? = null

    private val writeWatchdogRunnable = Runnable {
        if (writeInFlight) {
            writeInFlight = false
            drainTxQueue()
        }
    }

    private val singleShotTimeoutRunnable = Runnable {
        if (_measureMode.value == MeasureMode.SINGLE_SHOT) {
            postMessage("Quá thời gian đo 1 phát (3.5s) — đang tắt laser...")
            stopAndDrainInternal(afterDrain = null)
        }
    }

    private val continuousWatchdogRunnable = Runnable {
        if (_measureMode.value == MeasureMode.CONTINUOUS && _connected.value) {
            enqueueTx(Nf274sProtocol.CMD_MEASURE)
            armContinuousWatchdog()
        }
    }

    private val continuousRetryRunnable = Runnable {
        if (_measureMode.value == MeasureMode.CONTINUOUS && _connected.value) {
            enqueueTx(Nf274sProtocol.CMD_MEASURE)
            armContinuousWatchdog()
        }
    }

    private val stopDrainTimeoutRunnable = Runnable {
        if (_measureMode.value == MeasureMode.STOPPING) {
            completeDrain()
        }
    }

    private fun setMode(mode: MeasureMode) {
        _measureMode.value = mode
        _continuousMode.value = (mode == MeasureMode.CONTINUOUS)
        _singleShotBusy.value = (mode == MeasureMode.SINGLE_SHOT)
    }

    private fun armContinuousWatchdog() {
        handler.removeCallbacks(continuousWatchdogRunnable)
        handler.postDelayed(continuousWatchdogRunnable, 1800L)
    }

    private fun cancelAllMeasureTimers() {
        handler.removeCallbacks(singleShotTimeoutRunnable)
        handler.removeCallbacks(continuousWatchdogRunnable)
        handler.removeCallbacks(continuousRetryRunnable)
        handler.removeCallbacks(stopDrainTimeoutRunnable)
    }

    private fun postMessage(msg: String) {
        handler.post { onMessage(msg) }
    }

    fun hasScanPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }
    }

    fun hasConnectPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun isLocationEnabled(): Boolean {
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return true
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                lm.isLocationEnabled
            } else {
                @Suppress("DEPRECATION")
                lm.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                    lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
            }
        } catch (_: Exception) {
            true
        }
    }

    fun setShowAllBle(showAll: Boolean) {
        _showAllBle.value = showAll
        publishScannedList()
    }

    private fun extractDeviceName(dev: BluetoothDevice, record: ScanRecord?): String {
        val fromRecord = record?.deviceName?.trim()
        if (!fromRecord.isNullOrEmpty()) return fromRecord
        val fromDev = try {
            dev.name?.trim()
        } catch (_: SecurityException) {
            null
        }
        if (!fromDev.isNullOrEmpty()) return fromDev
        return ""
    }

    private fun isLaserCandidate(name: String, record: ScanRecord?): Boolean {
        val up = name.uppercase()
        if (up.contains("NF27") || up.contains("NF-27") || up.contains("NOYAFA") || up.contains("LASER")) {
            return true
        }
        val uuids = record?.serviceUuids ?: return false
        return uuids.any { it.uuid == Nf274sProtocol.SERVICE_UUID }
    }

    private fun publishScannedList() {
        val showAll = _showAllBle.value
        val filtered = allSeenDevices.values
            .filter { showAll || it.isLaserMatch }
            .sortedWith(
                compareByDescending<ScannedLaserDevice> { it.isLaserMatch }
                    .thenByDescending { if (it.rssi == 0) -120 else it.rssi }
            )
        _scannedDevices.value = filtered
    }

    private fun handleScanResult(result: ScanResult) {
        val dev = result.device ?: return
        val addr = dev.address?.uppercase() ?: return
        discoveredDevices[addr] = dev
        seenMacsForCount.add(addr)
        _totalBleSeen.value = seenMacsForCount.size

        val rawName = extractDeviceName(dev, result.scanRecord)
        val isLaser = isLaserCandidate(rawName, result.scanRecord)

        val targetMac = pendingReconnectTargetMac
        if (targetMac != null && addr.equals(targetMac, ignoreCase = true)) {
            pendingReconnectTargetMac = null
            stopScanInternal(updateStatus = false)
            scheduleConnect(dev, addr, delayMs = 280L)
            return
        }

        val existing = allSeenDevices[addr]
        val displayName = when {
            rawName.isNotEmpty() -> rawName
            existing != null && existing.name.isNotEmpty() -> existing.name
            isLaser -> "NF-274S (${addr.takeLast(5)})"
            else -> "BLE (${addr.takeLast(5)})"
        }

        if (isLaser || rawName.isNotEmpty() || existing != null) {
            val prevMatch = existing?.isLaserMatch == true
            allSeenDevices[addr] = ScannedLaserDevice(
                name = displayName,
                address = addr,
                rssi = result.rssi,
                isLaserMatch = isLaser || prevMatch
            )
            publishScannedList()
        }
    }

    private val keepAliveRunnable = object : Runnable {
        override fun run() {
            if (_connected.value) {
                // ONLY poll CMD_STATE (0x82) while completely IDLE and TX queue is empty
                if (_measureMode.value == MeasureMode.IDLE && !writeInFlight && txQueue.isEmpty()) {
                    enqueueTx(Nf274sProtocol.CMD_STATE)
                }
                handler.postDelayed(this, 2500L)
            }
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            handler.post { handleScanResult(result) }
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            handler.post {
                for (r in results) handleScanResult(r)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            handler.post {
                scanning = false
                _isScanning.value = false
                stopScanRunnable?.let { handler.removeCallbacks(it) }
                stopScanRunnable = null
                val reason = when (errorCode) {
                    SCAN_FAILED_ALREADY_STARTED -> "Đang quét sẵn (code 1)"
                    SCAN_FAILED_APPLICATION_REGISTRATION_FAILED -> "Lỗi đăng ký BLE hệ thống (code 2) — tắt/bật lại Bluetooth trên máy"
                    SCAN_FAILED_INTERNAL_ERROR -> "Lỗi nội bộ Bluetooth (code 3) — thử tắt/bật Bluetooth"
                    SCAN_FAILED_FEATURE_UNSUPPORTED -> "Thiết bị không hỗ trợ quét BLE (code 4)"
                    SCAN_FAILED_OUT_OF_HARDWARE_RESOURCES -> "Hết tài nguyên BLE (code 5)"
                    SCAN_FAILED_SCANNING_TOO_FREQUENTLY -> "Quét quá nhanh trên Android/MIUI (code 6) — đợi 10 giây rồi quét lại"
                    else -> "Lỗi quét BLE (code $errorCode)"
                }
                _statusText.value = reason
                postMessage(reason)
            }
        }
    }

    private fun refreshDeviceCache(g: BluetoothGatt): Boolean {
        return try {
            val method = g.javaClass.getMethod("refresh")
            (method.invoke(g) as? Boolean) == true
        } catch (_: Exception) {
            false
        }
    }

    private fun describeGattError(status: Int): String = when (status) {
        133 -> "Lỗi GATT 133 (tắt Bluetooth trên PC/điện thoại khác đang giữ thước, bật thước rồi thử lại)"
        8 -> "Hết thời gian kết nối GATT 8 (thước ở xa hoặc đã tự tắt)"
        19 -> "Thước đã chủ động ngắt kết nối (GATT 19)"
        22 -> "Thiết bị đã ngắt kết nối (GATT 22)"
        62 -> "Không thể thiết lập liên kết BLE (GATT 62 — kiểm tra thước đang mở)"
        129 -> "Lỗi nội bộ GATT 129 (thử tắt/bật Bluetooth)"
        else -> "Ngắt kết nối BLE (GATT $status)"
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            handler.post {
                if (g !== gatt) {
                    runCatching { g.close() }
                    return@post
                }
                cancelConnectTimeout()

                if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                    retryCount = 0
                    _statusText.value = "Đã kết nối GATT, đang tìm dịch vụ..."
                    handler.postDelayed({
                        if (g !== gatt) return@postDelayed
                        val ok = try {
                            g.discoverServices()
                        } catch (e: Exception) {
                            _statusText.value = "Lỗi tìm dịch vụ: ${e.message}"
                            false
                        }
                        if (!ok) {
                            _statusText.value = "Không khởi chạy được discoverServices()"
                            closeGattLocked(g)
                        }
                    }, 350L)
                } else {
                    val wasConnected = _connected.value
                    resetMeasurementStateLocked()
                    handler.removeCallbacks(keepAliveRunnable)
                    _connected.value = false
                    writeChar = null

                    val targetAddr = currentTargetAddress
                    val shouldRetry = !wasConnected && targetAddr != null && status != 0 && retryCount < maxRetries
                    if (shouldRetry) {
                        refreshDeviceCache(g)
                    }
                    closeGattLocked(g)

                    if (shouldRetry && targetAddr != null) {
                        retryCount++
                        _statusText.value = "Lỗi GATT $status — đang thử nối lại ($retryCount/$maxRetries)..."
                        val dev = discoveredDevices[targetAddr] ?: runCatching { adapter?.getRemoteDevice(targetAddr) }.getOrNull()
                        if (dev != null) {
                            scheduleConnect(dev, targetAddr, delayMs = 650L)
                            return@post
                        }
                    }

                    val msg = if (status == BluetoothGatt.GATT_SUCCESS) {
                        "Đã ngắt kết nối thước"
                    } else {
                        describeGattError(status)
                    }
                    _statusText.value = msg
                    postMessage(msg)
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            handler.post {
                if (g !== gatt) return@post
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    _statusText.value = "Lỗi tìm dịch vụ GATT ($status)"
                    closeGattLocked(g)
                    return@post
                }
                val svc = g.getService(Nf274sProtocol.SERVICE_UUID)
                if (svc == null) {
                    val targetAddr = currentTargetAddress
                    if (retryCount < 1 && targetAddr != null) {
                        retryCount++
                        refreshDeviceCache(g)
                        closeGattLocked(g)
                        _statusText.value = "Làm mới cache GATT, đang thử lại..."
                        val dev = discoveredDevices[targetAddr] ?: runCatching { adapter?.getRemoteDevice(targetAddr) }.getOrNull()
                        if (dev != null) {
                            scheduleConnect(dev, targetAddr, delayMs = 650L)
                            return@post
                        }
                    }
                    val foundUuids = g.services.joinToString(", ") { it.uuid.toString().substring(4, 8).uppercase() }
                    _statusText.value = "Không thấy Service FFF0 trên thiết bị này (có: $foundUuids)"
                    closeGattLocked(g)
                    return@post
                }
                writeChar = svc.getCharacteristic(Nf274sProtocol.WRITE_UUID)
                val notifyChar = svc.getCharacteristic(Nf274sProtocol.NOTIFY_UUID)
                if (writeChar == null || notifyChar == null) {
                    _statusText.value = "Thiếu kênh FFF6/FFF7 của NF-274S"
                    closeGattLocked(g)
                    return@post
                }

                val notifSet = g.setCharacteristicNotification(notifyChar, true)
                if (!notifSet) {
                    _statusText.value = "Không bật được setCharacteristicNotification"
                    closeGattLocked(g)
                    return@post
                }

                val desc = notifyChar.getDescriptor(Nf274sProtocol.CCCD_UUID)
                if (desc != null) {
                    val props = notifyChar.properties
                    val enableVal = if ((props and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) {
                        BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    } else if ((props and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0) {
                        BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                    } else {
                        BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    }

                    val writeStarted = try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            g.writeDescriptor(desc, enableVal) == BluetoothStatusCodes.SUCCESS
                        } else {
                            @Suppress("DEPRECATION")
                            desc.value = enableVal
                            @Suppress("DEPRECATION")
                            g.writeDescriptor(desc)
                        }
                    } catch (e: Exception) {
                        _statusText.value = "Lỗi ghi CCCD: ${e.message}"
                        false
                    }
                    if (!writeStarted) {
                        _statusText.value = "Không bật được Notify trên kênh FFF7"
                        closeGattLocked(g)
                    }
                } else {
                    markReady(g)
                }
            }
        }

        override fun onDescriptorWrite(
            g: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            handler.post {
                if (g !== gatt) return@post
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    markReady(g)
                } else {
                    _statusText.value = "Lỗi bật Notify CCCD (GATT $status)"
                    closeGattLocked(g)
                }
            }
        }

        override fun onCharacteristicWrite(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            handler.post {
                if (g !== gatt) return@post
                handler.removeCallbacks(writeWatchdogRunnable)
                writeInFlight = false
                drainTxQueue()
            }
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            if (g !== gatt) return
            val copy = value.copyOf()
            handler.post { handleIncomingBytesOnMain(copy) }
        }

        @Deprecated("Deprecated in Android 13")
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            if (g !== gatt) return
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                @Suppress("DEPRECATION")
                val v = characteristic.value?.copyOf() ?: return
                handler.post { handleIncomingBytesOnMain(v) }
            }
        }
    }

    private fun closeGattLocked(g: BluetoothGatt) {
        if (gatt === g) {
            gatt = null
        }
        runCatching { g.disconnect() }
        runCatching { g.close() }
    }

    private fun cancelConnectTimeout() {
        connectTimeoutRunnable?.let { handler.removeCallbacks(it) }
        connectTimeoutRunnable = null
    }

    private fun resetMeasurementStateLocked() {
        cancelAllMeasureTimers()
        handler.removeCallbacks(writeWatchdogRunnable)
        txQueue.clear()
        writeInFlight = false
        pendingAfterDrain = null
        setMode(MeasureMode.IDLE)
        _laserOn.value = false
        _liveMm.value = null
    }

    private fun markReady(g: BluetoothGatt) {
        resetMeasurementStateLocked()
        _connected.value = true
        val nm = try {
            g.device.name?.takeIf { it.isNotBlank() }
        } catch (_: SecurityException) {
            null
        } ?: allSeenDevices[g.device.address?.uppercase()]?.name ?: g.device.address
        _deviceName.value = nm
        _statusText.value = "Đã kết nối $nm"
        postMessage("Sẵn sàng nhận số đo từ $nm")
        handler.postDelayed({ sendState() }, 200L)
        handler.removeCallbacks(keepAliveRunnable)
        handler.postDelayed(keepAliveRunnable, 2500L)
    }

    // =========================================================================
    // RX PACKET ROUTER (ALWAYS RUNS ON MAIN LOOPER — ZERO RACE CONDITIONS)
    // =========================================================================
    private fun handleIncomingBytesOnMain(data: ByteArray) {
        when (val res = Nf274sProtocol.parseFrame(data)) {
            is Nf274sProtocol.ParseResult.Ack -> {
                if (res.cmd == 0x82) {
                    if (res.statusS1 >= 0) _statusS1.value = res.statusS1
                    if (res.statusS0 >= 0) {
                        _statusS0.value = res.statusS0
                        if (_measureMode.value == MeasureMode.IDLE) {
                            _laserOn.value = (res.statusS0 and 0x08) != 0
                        }
                    }
                } else if (res.cmd == 0x81) {
                    if (_measureMode.value == MeasureMode.STOPPING) {
                        completeDrain()
                    }
                }
            }

            is Nf274sProtocol.ParseResult.Distance -> {
                when (_measureMode.value) {
                    MeasureMode.STOPPING -> {
                        // Discard mid-flight 0x83 packet drained prior to 0x81 0x00 ACK
                        return
                    }
                    MeasureMode.SINGLE_SHOT -> {
                        handler.removeCallbacks(singleShotTimeoutRunnable)
                        setMode(MeasureMode.IDLE)
                        _laserOn.value = false
                        _liveMm.value = res.mm
                        // Meter already turned laser OFF automatically after 83 00 -> emit strictly 1 reading!
                        onDistanceMm(res.mm)
                        handler.postDelayed({
                            if (_measureMode.value == MeasureMode.IDLE && _connected.value) {
                                enqueueTx(Nf274sProtocol.CMD_STATE)
                            }
                        }, 140L)
                    }
                    MeasureMode.CONTINUOUS -> {
                        // Live display ONLY (never commits until user taps LẤY SỐ ĐO!)
                        _liveMm.value = res.mm
                        _laserOn.value = true
                        // 0ms gap -> immediate next 83 00 keeps laser tracking at max hardware speed (~2.2 Hz)
                        enqueueTx(Nf274sProtocol.CMD_MEASURE)
                        armContinuousWatchdog()
                    }
                    MeasureMode.IDLE -> {
                        // Genuine physical MEAS button press on the NF-274S meter
                        val now = System.currentTimeMillis()
                        if (res.mm == lastPhysMm && (now - lastPhysTs) < 350L) return
                        lastPhysMm = res.mm
                        lastPhysTs = now
                        _laserOn.value = false
                        _liveMm.value = res.mm
                        onDistanceMm(res.mm)
                    }
                }
            }

            is Nf274sProtocol.ParseResult.InvalidReading -> {
                when (_measureMode.value) {
                    MeasureMode.STOPPING -> return
                    MeasureMode.SINGLE_SHOT -> {
                        handler.removeCallbacks(singleShotTimeoutRunnable)
                        setMode(MeasureMode.IDLE)
                        _laserOn.value = false
                        postMessage("Thước báo lỗi đo ('N') — hướng tia laser tới bề mặt > 5cm rồi bấm lại")
                        handler.postDelayed({
                            if (_measureMode.value == MeasureMode.IDLE && _connected.value) {
                                enqueueTx(Nf274sProtocol.CMD_STATE)
                            }
                        }, 140L)
                    }
                    MeasureMode.CONTINUOUS -> {
                        // Transient out-of-range while aiming around: keep continuous mode alive
                        handler.removeCallbacks(continuousRetryRunnable)
                        handler.postDelayed(continuousRetryRunnable, 120L)
                        armContinuousWatchdog()
                    }
                    MeasureMode.IDLE -> {
                        postMessage("Thước báo lỗi đo ('N') — hướng tia laser tới mục tiêu > 5cm")
                    }
                }
            }

            else -> Unit
        }
    }

    // =========================================================================
    // SERIALIZED MEASUREMENT COMMANDS (HARDWARE-VERIFIED NF-274S PROTOCOL)
    // =========================================================================

    private fun stopAndDrainInternal(afterDrain: (() -> Unit)?) {
        pendingAfterDrain = afterDrain
        cancelAllMeasureTimers()
        txQueue.clear()
        setMode(MeasureMode.STOPPING)
        _liveMm.value = null
        if (_connected.value) {
            enqueueTx(Nf274sProtocol.CMD_LASER_OFF)
            handler.postDelayed(stopDrainTimeoutRunnable, 1500L)
        } else {
            completeDrain()
        }
    }

    private fun completeDrain() {
        handler.removeCallbacks(stopDrainTimeoutRunnable)
        val next = pendingAfterDrain
        pendingAfterDrain = null
        setMode(MeasureMode.IDLE)
        _laserOn.value = false
        if (next != null && _connected.value) {
            handler.postDelayed({ next.invoke() }, 80L)
        } else if (_connected.value) {
            handler.postDelayed({
                if (_measureMode.value == MeasureMode.IDLE && _connected.value) {
                    enqueueTx(Nf274sProtocol.CMD_STATE)
                }
            }, 120L)
        }
    }

    private fun executeSingleShotNow() {
        if (!_connected.value) return
        cancelAllMeasureTimers()
        txQueue.clear()
        setMode(MeasureMode.SINGLE_SHOT)
        _laserOn.value = true
        _liveMm.value = null
        handler.postDelayed(singleShotTimeoutRunnable, 3500L)
        // Hardware-verified: AA 55 83 00 0D 71 ALONE shoots laser, returns 1 reading, and turns laser OFF!
        enqueueTx(Nf274sProtocol.CMD_MEASURE)
    }

    private fun executeStartContinuousNow() {
        if (!_connected.value) return
        cancelAllMeasureTimers()
        txQueue.clear()
        setMode(MeasureMode.CONTINUOUS)
        _laserOn.value = true
        _liveMm.value = null
        enqueueTx(Nf274sProtocol.CMD_MEASURE)
        armContinuousWatchdog()
    }

    /** Mode 1: Single-shot auto-off — 1 tap -> strictly 1 measurement -> laser ends OFF automatically. */
    fun triggerSingleMeasure(): Boolean {
        if (!_connected.value) {
            postMessage("Chưa kết nối thước NF-274S")
            return false
        }
        handler.post {
            when (_measureMode.value) {
                MeasureMode.SINGLE_SHOT -> return@post // Debounce: ignore double-tap while shooting
                MeasureMode.CONTINUOUS, MeasureMode.STOPPING -> stopAndDrainInternal { executeSingleShotNow() }
                MeasureMode.IDLE -> executeSingleShotNow()
            }
        }
        return true
    }

    /** Mode 2: Continuous live preview — laser tracks continuously, NEVER auto-commits until takeLiveMeasurement(). */
    fun startContinuous(): Boolean {
        if (!_connected.value) {
            postMessage("Chưa kết nối thước NF-274S")
            return false
        }
        handler.post {
            when (_measureMode.value) {
                MeasureMode.CONTINUOUS -> return@post
                MeasureMode.SINGLE_SHOT, MeasureMode.STOPPING -> stopAndDrainInternal { executeStartContinuousNow() }
                MeasureMode.IDLE -> executeStartContinuousNow()
            }
        }
        return true
    }

    /** Stop continuous tracking, drain any mid-flight 83 00 frame, and turn laser OFF cleanly. */
    fun stopContinuous(): Boolean {
        handler.post {
            stopAndDrainInternal(afterDrain = null)
        }
        return true
    }

    /** Capture current liveMm ONLY while continuous mode is active, and commit strictly 1 reading into the drawing. */
    fun takeLiveMeasurement(): Boolean {
        if (_measureMode.value != MeasureMode.CONTINUOUS) {
            postMessage("Hãy bật [ĐO LIÊN TIẾP] trước rồi bấm [LẤY SỐ ĐO]")
            return false
        }
        val mm = _liveMm.value
        if (mm == null || mm <= 0) {
            postMessage("Đang chờ số đo LIVE từ thước...")
            return false
        }
        handler.post { onDistanceMm(mm) }
        return true
    }

    /** Toggle aiming laser dot ON (81 01) so user can aim before shooting, or turn OFF (81 00). */
    fun toggleAimLaser(): Boolean {
        if (!_connected.value) {
            postMessage("Chưa kết nối thước NF-274S")
            return false
        }
        handler.post {
            if (_measureMode.value == MeasureMode.CONTINUOUS || _laserOn.value) {
                stopAndDrainInternal(afterDrain = null)
            } else if (_measureMode.value == MeasureMode.IDLE) {
                _laserOn.value = true
                enqueueTx(Nf274sProtocol.CMD_LASER_ON)
                handler.postDelayed({
                    if (_measureMode.value == MeasureMode.IDLE && _connected.value) {
                        enqueueTx(Nf274sProtocol.CMD_STATE)
                    }
                }, 360L)
            }
        }
        return true
    }

    fun sendMeasure() = triggerSingleMeasure()
    fun sendLaserOn() = toggleAimLaser()
    fun sendLaserOff() = stopContinuous()
    fun sendState() {
        handler.post {
            if (_connected.value && _measureMode.value == MeasureMode.IDLE) {
                enqueueTx(Nf274sProtocol.CMD_STATE)
            }
        }
    }

    private fun enqueueTx(bytes: ByteArray) {
        if (!_connected.value || gatt == null || writeChar == null) return
        txQueue.addLast(bytes)
        if (!writeInFlight) {
            drainTxQueue()
        }
    }

    private fun drainTxQueue() {
        if (writeInFlight) return
        val next = txQueue.removeFirstOrNull() ?: return
        val g = gatt ?: run { txQueue.clear(); return }
        val ch = writeChar ?: run { txQueue.clear(); return }
        val writeType = if ((ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        }
        val started = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeCharacteristic(ch, next, writeType) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                ch.writeType = writeType
                @Suppress("DEPRECATION")
                ch.value = next
                @Suppress("DEPRECATION")
                g.writeCharacteristic(ch)
            }
        } catch (_: Exception) {
            false
        }
        if (started) {
            writeInFlight = true
            handler.removeCallbacks(writeWatchdogRunnable)
            handler.postDelayed(writeWatchdogRunnable, 160L)
        } else {
            // Brief retry if GATT controller busy
            txQueue.addFirst(next)
            handler.postDelayed({ drainTxQueue() }, 60L)
        }
    }

    // =========================================================================
    // SCANNING & CONNECTION MANAGEMENT (PRESERVED XIAOMI/MIUI/HYPEROS FIXES)
    // =========================================================================
    fun startScan(durationMs: Long = 10_000L) {
        val adp = adapter
        if (adp == null || !adp.isEnabled) {
            _statusText.value = "Hãy bật Bluetooth trên máy!"
            postMessage("Bluetooth đang tắt")
            return
        }
        if (!hasScanPermission() || !hasConnectPermission()) {
            _statusText.value = "Thiếu quyền Bluetooth / Vị trí — hãy cấp quyền trong Cài đặt"
            postMessage("Cần cấp quyền Bluetooth & Vị trí")
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S && !isLocationEnabled()) {
            _statusText.value = "Hãy bật Vị trí (GPS) trên máy để quét Bluetooth BLE!"
            postMessage("Cần bật Vị trí (GPS) để quét BLE trên Android 11 trở xuống")
            return
        }

        pendingReconnectTargetMac = null
        stopScanInternal(updateStatus = false)
        allSeenDevices.clear()
        seenMacsForCount.clear()
        _totalBleSeen.value = 0

        try {
            btManager.getConnectedDevices(BluetoothProfile.GATT)?.forEach { d ->
                val addr = d.address?.uppercase() ?: return@forEach
                val nm = runCatching { d.name?.trim() }.getOrNull() ?: ""
                if (isLaserCandidate(nm, null)) {
                    discoveredDevices[addr] = d
                    seenMacsForCount.add(addr)
                    allSeenDevices[addr] = ScannedLaserDevice(
                        name = nm.ifEmpty { "NF-274S (${addr.takeLast(5)})" },
                        address = addr,
                        rssi = 0,
                        isLaserMatch = true
                    )
                }
            }
        } catch (_: Exception) {}

        try {
            adp.bondedDevices?.forEach { d ->
                val addr = d.address?.uppercase() ?: return@forEach
                val nm = runCatching { d.name?.trim() }.getOrNull() ?: ""
                if (isLaserCandidate(nm, null)) {
                    discoveredDevices[addr] = d
                    seenMacsForCount.add(addr)
                    if (!allSeenDevices.containsKey(addr)) {
                        allSeenDevices[addr] = ScannedLaserDevice(
                            name = nm.ifEmpty { "NF-274S (${addr.takeLast(5)})" },
                            address = addr,
                            rssi = 0,
                            isLaserMatch = true
                        )
                    }
                }
            }
        } catch (_: Exception) {}

        _totalBleSeen.value = seenMacsForCount.size
        publishScannedList()

        val scanner = adp.bluetoothLeScanner
        if (scanner == null) {
            _statusText.value = "BluetoothLeScanner không khả dụng (hãy tắt/bật Bluetooth)"
            return
        }

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
            .build()

        try {
            scanning = true
            _isScanning.value = true
            _statusText.value = "Đang quét thước NF27-* (bấm nút bật thước)..."
            scanner.startScan(null, settings, scanCallback)
            val r = Runnable { stopScan() }
            stopScanRunnable = r
            handler.postDelayed(r, durationMs)
        } catch (se: SecurityException) {
            scanning = false
            _isScanning.value = false
            _statusText.value = "Hệ thống chặn quyền quét BLE — vào Cài đặt ứng dụng SIn cấp quyền Thiết bị ở gần & Vị trí"
            postMessage("Thiếu quyền BLE (SecurityException)")
        } catch (e: Exception) {
            scanning = false
            _isScanning.value = false
            _statusText.value = "Lỗi bắt đầu quét BLE: ${e.message}"
        }
    }

    fun stopScan() {
        stopScanInternal(updateStatus = true)
    }

    private fun stopScanInternal(updateStatus: Boolean) {
        stopScanRunnable?.let { handler.removeCallbacks(it) }
        stopScanRunnable = null
        if (scanning) {
            scanning = false
            _isScanning.value = false
            try {
                adapter?.bluetoothLeScanner?.stopScan(scanCallback)
            } catch (_: Exception) {}
        }
        if (updateStatus && !_connected.value) {
            val found = _scannedDevices.value
            val total = _totalBleSeen.value
            _statusText.value = when {
                found.isNotEmpty() -> "Chọn thước bên dưới để kết nối (${found.size} thiết bị)"
                total > 0 -> "Thấy $total thiết bị BLE nhưng chưa thấy NF27 — bật 'HIỆN TẤT CẢ BLE' hoặc bấm nút bật thước"
                !isLocationEnabled() -> "Không thấy thiết bị BLE nào — hãy bật Vị trí (GPS), tắt BT trên PC/máy khác rồi quét lại"
                else -> "Không thấy thước NF27-* (bấm nút bật thước, đảm bảo PC/máy khác không đang nối thước rồi quét lại)"
            }
        }
    }

    fun connect(address: String) {
        val addr = address.trim().uppercase()
        val adp = adapter
        if (adp == null || !adp.isEnabled) {
            _statusText.value = "Hãy bật Bluetooth!"
            return
        }
        if (!hasConnectPermission()) {
            _statusText.value = "Thiếu quyền BLUETOOTH_CONNECT — hãy cấp quyền Thiết bị ở gần"
            postMessage("Thiếu quyền kết nối Bluetooth")
            return
        }

        val wasScanning = scanning
        stopScanInternal(updateStatus = false)
        disconnectInternal(clearTarget = false)
        currentTargetAddress = addr
        retryCount = 0

        val cachedDev = discoveredDevices[addr]
        if (cachedDev != null) {
            scheduleConnect(cachedDev, addr, delayMs = if (wasScanning) 300L else 80L)
            return
        }

        if (hasScanPermission() && adp.bluetoothLeScanner != null) {
            _statusText.value = "Đang tìm lại thước $addr..."
            pendingReconnectTargetMac = addr
            val scanner = adp.bluetoothLeScanner
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build()
            try {
                scanning = true
                _isScanning.value = true
                scanner.startScan(null, settings, scanCallback)
                val fallback = Runnable {
                    if (pendingReconnectTargetMac == addr) {
                        pendingReconnectTargetMac = null
                        stopScanInternal(updateStatus = false)
                        val directDev = runCatching { adp.getRemoteDevice(addr) }.getOrNull()
                        if (directDev != null) {
                            scheduleConnect(directDev, addr, delayMs = 280L)
                        } else {
                            _statusText.value = "Không tìm thấy địa chỉ $addr"
                        }
                    }
                }
                stopScanRunnable = fallback
                handler.postDelayed(fallback, 2500L)
                return
            } catch (_: Exception) {
                pendingReconnectTargetMac = null
                stopScanInternal(updateStatus = false)
            }
        }

        val fallbackDev = runCatching { adp.getRemoteDevice(addr) }.getOrNull()
        if (fallbackDev != null) {
            scheduleConnect(fallbackDev, addr, delayMs = 100L)
        } else {
            _statusText.value = "Địa chỉ Bluetooth không hợp lệ: $addr"
        }
    }

    private fun scheduleConnect(device: BluetoothDevice, addr: String, delayMs: Long) {
        pendingConnectRunnable?.let { handler.removeCallbacks(it) }
        val label = runCatching { device.name?.takeIf { it.isNotBlank() } }.getOrNull()
            ?: allSeenDevices[addr]?.name
            ?: addr
        _statusText.value = "Đang kết nối $label..."
        val r = Runnable {
            pendingConnectRunnable = null
            connectInternal(device, addr)
        }
        pendingConnectRunnable = r
        handler.postDelayed(r, delayMs)
    }

    private fun connectInternal(device: BluetoothDevice, addr: String) {
        val old = gatt
        gatt = null
        if (old != null) {
            runCatching { old.disconnect() }
            runCatching { old.close() }
        }
        try {
            val newGatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
            if (newGatt == null) {
                _statusText.value = "connectGatt() trả về null cho $addr"
                return
            }
            gatt = newGatt
            cancelConnectTimeout()
            val timeout = Runnable {
                if (gatt === newGatt && !_connected.value) {
                    _statusText.value = "Quá thời gian kết nối $addr — bấm nút bật thước rồi thử lại"
                    closeGattLocked(newGatt)
                    postMessage("Kết nối BLE quá thời gian (12s)")
                }
            }
            connectTimeoutRunnable = timeout
            handler.postDelayed(timeout, 12_000L)
        } catch (se: SecurityException) {
            _statusText.value = "Thiếu quyền BLUETOOTH_CONNECT (SecurityException)"
            postMessage("Hãy cấp quyền Thiết bị ở gần trong Cài đặt ứng dụng SIn")
        } catch (e: Exception) {
            _statusText.value = "Lỗi kết nối: ${e.message}"
        }
    }

    fun disconnect() {
        disconnectInternal(clearTarget = true)
    }

    private fun disconnectInternal(clearTarget: Boolean) {
        pendingReconnectTargetMac = null
        pendingConnectRunnable?.let { handler.removeCallbacks(it) }
        pendingConnectRunnable = null
        cancelConnectTimeout()
        handler.removeCallbacks(keepAliveRunnable)
        resetMeasurementStateLocked()
        if (clearTarget) {
            currentTargetAddress = null
            retryCount = 0
        }
        _connected.value = false
        writeChar = null
        val old = gatt
        gatt = null
        if (old != null) {
            runCatching { old.disconnect() }
            runCatching { old.close() }
        }
    }
}
