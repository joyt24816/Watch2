package com.sakobi.watchapp

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import java.io.ByteArrayOutputStream
import java.util.Calendar
import java.util.LinkedList
import java.util.UUID

class WearfitBleManager(
    private val context: Context,
    private val onStatusChanged: (String, Boolean) -> Unit,
    private val onBatteryRead: (Int) -> Unit = {},
    private val onDeviceFound: (BluetoothDevice) -> Unit,
    private val onLog: (String) -> Unit = {}
) {
    companion object {
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        val BATTERY_SERVICE_UUID: UUID = UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb")
        val BATTERY_LEVEL_UUID: UUID = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb")

        val CMD_SERVICE_UUID: UUID = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
        val CMD_WRITE_UUID: UUID = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")

        val FILE_SERVICE_UUID: UUID = UUID.fromString("6e400011-b5a3-f393-e0a9-e50e24dcca9e")
        val FILE_WRITE_UUID: UUID = UUID.fromString("6e400012-b5a3-f393-e0a9-e50e24dcca9e")
    }

    private data class WriteRequest(
        val characteristic: BluetoothGattCharacteristic,
        val payload: ByteArray
    )

    private val bluetoothManager =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter? = bluetoothManager.adapter
    private val handler = Handler(Looper.getMainLooper())

    private var bluetoothGatt: BluetoothGatt? = null
    private var cmdWriteChar: BluetoothGattCharacteristic? = null
    private var fileWriteChar: BluetoothGattCharacteristic? = null
    private var isScanning = false

    private val writeQueue = LinkedList<WriteRequest>()
    private var isWriting = false
    private var activeUploadTotal = 0
    private var activeUploadSent = 0
    private var uploadProgressCb: ((Int) -> Unit)? = null
    private var uploadDoneCb: ((Boolean) -> Unit)? = null

    private val scanCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device ?: return
            onDeviceFound(device)
        }
    }

    @SuppressLint("MissingPermission")
    fun getKnownDevices(): List<BluetoothDevice> {
        val result = linkedMapOf<String, BluetoothDevice>()
        bluetoothAdapter?.bondedDevices?.forEach { result[it.address] = it }
        bluetoothManager.getConnectedDevices(BluetoothProfile.GATT).forEach { result[it.address] = it }
        return result.values.toList()
    }

    @SuppressLint("MissingPermission")
    fun startScan(durationMs: Long = 8_000L) {
        val scanner = bluetoothAdapter?.bluetoothLeScanner
        if (scanner == null || bluetoothAdapter?.isEnabled != true) {
            onStatusChanged("يرجى تشغيل البلوتوث أولاً", false)
            return
        }
        if (isScanning) return

        getKnownDevices().forEach { onDeviceFound(it) }

        isScanning = true
        onStatusChanged("جاري البحث عن X15 Max...", false)
        onLog("بدء البحث BLE (Low Latency)...")
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        scanner.startScan(null, settings, scanCallback)

        handler.postDelayed({ stopScan() }, durationMs)
    }

    @SuppressLint("MissingPermission")
    fun stopScan() {
        if (!isScanning) return
        isScanning = false
        try {
            bluetoothAdapter?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (_: Exception) {}
    }

    @SuppressLint("MissingPermission")
    fun connect(device: BluetoothDevice) {
        stopScan()
        onStatusChanged("جاري الاتصال بـ ${device.name ?: device.address}...", false)
        onLog("اتصال بـ ${device.name ?: "Device"} [${device.address}]")
        bluetoothGatt?.close()
        writeQueue.clear()
        isWriting = false

        bluetoothGatt = device.connectGatt(
            context,
            false,
            object : BluetoothGattCallback() {
                override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                    if (newState == BluetoothProfile.STATE_CONNECTED) {
                        handler.post {
                            onStatusChanged("متصل — جاري فحص الخدمات...", true)
                            onLog("تم الاتصال (status=$status). طلب MTU 247...")
                        }
                        gatt.requestMtu(247)
                        gatt.discoverServices()
                    } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                        cmdWriteChar = null
                        fileWriteChar = null
                        handler.post {
                            onStatusChanged("غير متصل (status=$status)", false)
                            onLog("انقطع الاتصال (status=$status)")
                        }
                    }
                }

                override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
                    handler.post { onLog("MTU=$mtu (status=$status)") }
                }

                override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                    cmdWriteChar = gatt.getService(CMD_SERVICE_UUID)?.getCharacteristic(CMD_WRITE_UUID)
                        ?: findFirstWritable(gatt)
                    fileWriteChar = gatt.getService(FILE_SERVICE_UUID)?.getCharacteristic(FILE_WRITE_UUID)
                        ?: cmdWriteChar

                    enableNotifyCharacteristics(gatt)

                    val batteryChar = gatt.getService(BATTERY_SERVICE_UUID)
                        ?.getCharacteristic(BATTERY_LEVEL_UUID)
                    if (batteryChar != null) {
                        gatt.readCharacteristic(batteryChar)
                    }

                    handler.post {
                        onLog("قناة الأوامر: ${cmdWriteChar?.uuid}")
                        onLog("قناة الواجهات: ${fileWriteChar?.uuid}")
                        if (cmdWriteChar != null) {
                            onStatusChanged("متصل الآن", true)
                            syncTime()
                        } else {
                            onStatusChanged("متصل (بدون قناة كتابة)", true)
                        }
                    }
                }

                @Deprecated("Deprecated in Java")
                override fun onCharacteristicChanged(
                    gatt: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic
                ) {
                    @Suppress("DEPRECATION")
                    val bytes = characteristic.value ?: return
                    val hex = bytes.take(16).joinToString(" ") { "%02X".format(it) }
                    handler.post {
                        onLog("رد الساعة [${characteristic.uuid.toString().substring(0, 8)}]: $hex")
                        if (bytes.size >= 8 && bytes[0] == 0xAB.toByte() && bytes[4] == 0x91.toByte()) {
                            val pct = bytes[7].toInt() and 0xFF
                            if (pct in 0..100) onBatteryRead(pct)
                        }
                    }
                }

                @Deprecated("Deprecated in Java")
                override fun onCharacteristicRead(
                    gatt: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic,
                    status: Int
                ) {
                    if (status == BluetoothGatt.GATT_SUCCESS && characteristic.uuid == BATTERY_LEVEL_UUID) {
                        @Suppress("DEPRECATION")
                        val level = characteristic.value?.firstOrNull()?.toInt()?.and(0xFF) ?: return
                        handler.post {
                            onBatteryRead(level)
                            onLog("مستوى البطارية: $level%")
                        }
                    }
                }

                override fun onCharacteristicWrite(
                    gatt: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic,
                    status: Int
                ) {
                    handler.post {
                        isWriting = false
                        if (activeUploadTotal > 0 && characteristic.uuid == fileWriteChar?.uuid) {
                            activeUploadSent++
                            val pct = minOf(100, (activeUploadSent * 100) / activeUploadTotal)
                            uploadProgressCb?.invoke(pct)
                            if (writeQueue.isEmpty()) {
                                val done = uploadDoneCb
                                activeUploadTotal = 0
                                uploadProgressCb = null
                                uploadDoneCb = null
                                done?.invoke(status == BluetoothGatt.GATT_SUCCESS)
                            }
                        }
                        drainWriteQueue()
                    }
                }
            },
            BluetoothDevice.TRANSPORT_LE
        )
    }

    @SuppressLint("MissingPermission")
    private fun enableNotifyCharacteristics(gatt: BluetoothGatt) {
        for (service in gatt.services) {
            for (ch in service.characteristics) {
                val props = ch.properties
                if ((props and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0 ||
                    (props and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0
                ) {
                    gatt.setCharacteristicNotification(ch, true)
                    val desc = ch.getDescriptor(CCCD_UUID)
                    if (desc != null) {
                        @Suppress("DEPRECATION")
                        desc.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        @Suppress("DEPRECATION")
                        gatt.writeDescriptor(desc)
                    }
                }
            }
        }
    }

    private fun findFirstWritable(gatt: BluetoothGatt): BluetoothGattCharacteristic? {
        return gatt.services
            .flatMap { it.characteristics }
            .firstOrNull { ch ->
                (ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0) ||
                    (ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0)
            }
    }

    private fun enqueueCommand(payload: ByteArray) {
        val ch = cmdWriteChar ?: return
        writeQueue.add(WriteRequest(ch, payload))
        drainWriteQueue()
    }

    @SuppressLint("MissingPermission")
    private fun drainWriteQueue() {
        if (isWriting || writeQueue.isEmpty()) return
        val gatt = bluetoothGatt ?: return
        val req = writeQueue.poll() ?: return

        isWriting = true
        @Suppress("DEPRECATION")
        req.characteristic.value = req.payload
        @Suppress("DEPRECATION")
        val started = gatt.writeCharacteristic(req.characteristic)
        if (!started) {
            isWriting = false
            onLog("فشل بدء الكتابة BLE")
        }
    }

    fun syncTime() {
        val cal = Calendar.getInstance()
        val year = cal.get(Calendar.YEAR)
        val payload = byteArrayOf(
            0xAB.toByte(), 0x00, 0x0B, 0xFF.toByte(), 0x93.toByte(), 0x80.toByte(), 0x00,
            ((year shr 8) and 0xFF).toByte(), (year and 0xFF).toByte(),
            (cal.get(Calendar.MONTH) + 1).toByte(),
            cal.get(Calendar.DAY_OF_MONTH).toByte(),
            cal.get(Calendar.HOUR_OF_DAY).toByte(),
            cal.get(Calendar.MINUTE).toByte(),
            cal.get(Calendar.SECOND).toByte()
        )
        onLog("مزامنة الوقت مع الساعة...")
        enqueueCommand(payload)
    }

    @SuppressLint("MissingPermission")
    fun isCallAudioConnected(): Boolean {
        val adapter = bluetoothAdapter ?: return false
        return adapter.getProfileConnectionState(BluetoothProfile.HEADSET) ==
            BluetoothProfile.STATE_CONNECTED
    }

    fun sendIncomingCallNotification(callerNumber: String) {
        val clean = callerNumber.take(24).toByteArray(Charsets.UTF_8)
        val payload = byteArrayOf(
            0xAB.toByte(), 0x00, (clean.size + 5).toByte(),
            0xFF.toByte(), 0x72, 0x00, 0x01, 0x00
        ) + clean
        onLog("إرسال تنبيه مكالمة: $callerNumber")
        enqueueCommand(payload)
    }

    fun sendMessageNotification(appName: String, sender: String, body: String) {
        val appId: Byte = when (appName) {
            "WhatsApp" -> 0x09
            "Messenger" -> 0x07
            "SMS" -> 0x03
            else -> 0x03
        }
        val combined = "$sender: $body".take(64).toByteArray(Charsets.UTF_8)
        val payload = byteArrayOf(
            0xAB.toByte(), 0x00, (combined.size + 5).toByte(),
            0xFF.toByte(), 0x72, 0x00, appId, 0x00
        ) + combined
        onLog("إرسال رسالة ($appName): $sender")
        enqueueCommand(payload)
    }

    fun sendWatchFaceBitmap(bitmap: Bitmap, onProgress: (Int) -> Unit, onDone: (Boolean) -> Unit) {
        val scaled = Bitmap.createScaledBitmap(bitmap, 466, 466, true)
        val bos = ByteArrayOutputStream()
        for (y in 0 until 466) {
            for (x in 0 until 466) {
                val px = scaled.getPixel(x, y)
                val r = (px shr 19) and 0x1F
                val g = (px shr 10) and 0x3F
                val b = (px shr 3) and 0x1F
                val rgb565 = (r shl 11) or (g shl 5) or b
                bos.write(rgb565 and 0xFF)
                bos.write((rgb565 shr 8) and 0xFF)
            }
        }
        sendWatchFaceBytes(bos.toByteArray(), onProgress, onDone)
    }

    fun sendWatchFaceBytes(data: ByteArray, onProgress: (Int) -> Unit, onDone: (Boolean) -> Unit) {
        val ch = fileWriteChar
        if (ch == null || bluetoothGatt == null) {
            onDone(false)
            return
        }
        val chunkSize = 240
        val chunks = mutableListOf<ByteArray>()
        var offset = 0
        while (offset < data.size) {
            val end = minOf(offset + chunkSize, data.size)
            chunks.add(data.copyOfRange(offset, end))
            offset = end
        }
        activeUploadTotal = chunks.size
        activeUploadSent = 0
        uploadProgressCb = onProgress
        uploadDoneCb = onDone
        onLog("إرسال الواجهة عبر ${ch.uuid.toString().substring(0, 8)} (${chunks.size} حزمة)...")
        chunks.forEach { writeQueue.add(WriteRequest(ch, it)) }
        drainWriteQueue()
    }

    @SuppressLint("MissingPermission")
    fun disconnect() {
        writeQueue.clear()
        isWriting = false
        bluetoothGatt?.disconnect()
        bluetoothGatt?.close()
        bluetoothGatt = null
        cmdWriteChar = null
        fileWriteChar = null
    }
}
