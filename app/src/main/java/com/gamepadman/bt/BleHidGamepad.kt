package com.gamepadman.bt

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import com.gamepadman.core.HidReports
import com.gamepadman.core.PadHub
import com.gamepadman.layout.Store
import java.util.ArrayDeque
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * BLE HID / HID over GATT fallback for phones that cannot use the Classic Bluetooth HID device
 * profile. The phone acts as a GATT peripheral, advertises the HID service, and sends input
 * reports through the Report characteristic's notification.
 */
@Suppress("DEPRECATION")
@SuppressLint("MissingPermission")
object BleHidGamepad {
    private const val TAG = "GamepadManBleHid"

    private val HID_SERVICE = shortUuid(0x1812)
    private val HID_INFORMATION = shortUuid(0x2A4A)
    private val REPORT_MAP = shortUuid(0x2A4B)
    private val HID_CONTROL_POINT = shortUuid(0x2A4C)
    private val REPORT = shortUuid(0x2A4D)
    private val PROTOCOL_MODE = shortUuid(0x2A4E)
    private val DEVICE_INFORMATION = shortUuid(0x180A)
    private val MANUFACTURER_NAME = shortUuid(0x2A29)
    private val MODEL_NUMBER = shortUuid(0x2A24)
    private val PNP_ID = shortUuid(0x2A50)
    private val BATTERY_SERVICE = shortUuid(0x180F)
    private val BATTERY_LEVEL = shortUuid(0x2A19)
    private val CCCD = shortUuid(0x2902)
    private val REPORT_REFERENCE = shortUuid(0x2908)

    private val descriptor by lazy { HidReports.xboxBleDescriptor() }

    @Volatile private var ctx: Context? = null
    @Volatile private var wanted = false
    @Volatile private var server: BluetoothGattServer? = null
    @Volatile private var reportChar: BluetoothGattCharacteristic? = null
    @Volatile private var outputChar: BluetoothGattCharacteristic? = null
    @Volatile private var lastRumble = 0
    @Volatile private var lastVibrateAt = 0L
    @Volatile private var servicesReady = false
    @Volatile private var advertising = false
    @Volatile private var advertisingPending = false
    @Volatile private var emit: ((BtGamepad.Status) -> Unit)? = null

    private var originalName: String? = null
    private val pendingServices = ArrayDeque<BluetoothGattService>()
    private val serviceLock = Any()
    private val connected = ConcurrentHashMap<String, BluetoothDevice>()
    private val subscribed = ConcurrentHashMap.newKeySet<String>()

    fun hasPermission(c: Context): Boolean =
        Build.VERSION.SDK_INT < 31 ||
            c.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    fun start(c: Context, name: String, onStatus: (BtGamepad.Status) -> Unit) {
        val app = c.applicationContext
        ctx = app
        wanted = true
        emit = onStatus
        publish(BtGamepad.Status(BtGamepad.Phase.STARTING, message = "Starting BLE HID fallback"))

        val manager = app.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = manager?.adapter
        if (manager == null || adapter == null) {
            publish(BtGamepad.Status(BtGamepad.Phase.UNSUPPORTED, message = "This device has no Bluetooth"))
            return
        }
        if (!adapter.isEnabled) {
            publish(BtGamepad.Status(BtGamepad.Phase.BT_DISABLED))
            return
        }
        applyName(adapter, name)

        if (server != null) {
            startAdvertising(adapter)
            return
        }

        val s = try {
            manager.openGattServer(app, gattCallback)
        } catch (t: Throwable) {
            Log.w(TAG, "openGattServer failed", t)
            null
        }
        if (s == null) {
            publish(BtGamepad.Status(BtGamepad.Phase.UNSUPPORTED, message = "BLE GATT server is not available"))
            return
        }
        server = s
        servicesReady = false
        synchronized(serviceLock) {
            pendingServices.clear()
            pendingServices.add(hidService())
            pendingServices.add(deviceInformationService())
            pendingServices.add(batteryService())
        }
        addNextService()
    }

    /** Re-start advertising if the app returned to the foreground without a host connection. */
    fun onForeground(c: Context) {
        if (!wanted) return
        ctx = c.applicationContext
        val adapter = adapter(c) ?: return
        if (!adapter.isEnabled) return
        if (server == null) {
            start(c, Store.bleName, emit ?: return)
            return
        }
        if (connected.isEmpty()) startAdvertising(adapter)
    }

    fun onBluetoothState(on: Boolean, c: Context) {
        if (!wanted) return
        if (!on) {
            stopAdvertising()
            closeServer()
            PadHub.ble.setSink(null)
            publish(BtGamepad.Status(BtGamepad.Phase.BT_DISABLED))
            return
        }
        start(c, Store.bleName, emit ?: return)
    }

    fun stop() {
        if (!wanted && server == null) return
        wanted = false
        Log.d(TAG, "stop")
        PadHub.ble.setSink(null)
        stopAdvertising()
        closeServer()
        restoreName()
        publish(BtGamepad.Status(BtGamepad.Phase.OFF))
    }

    fun disconnect() {
        val s = server ?: return
        connected.values.forEach { device ->
            runCatching { s.cancelConnection(device) }
        }
    }

    private fun adapter(c: Context): BluetoothAdapter? =
        (c.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    private fun publish(status: BtGamepad.Status) {
        Log.d(TAG, "${status.phase}: ${status.message ?: status.host.orEmpty()}")
        emit?.invoke(status)
    }

    private fun publishReady() {
        publish(BtGamepad.Status(BtGamepad.Phase.BLE_READY, message = "BLE HID fallback — waiting for a host"))
    }

    private fun publishConnected() {
        val device = connected.values.firstOrNull()
        publish(BtGamepad.Status(BtGamepad.Phase.BLE_CONNECTED, device?.name ?: device?.address))
    }

    private fun fail(message: String, phase: BtGamepad.Phase = BtGamepad.Phase.ERROR) {
        Log.w(TAG, message)
        publish(BtGamepad.Status(phase, message = message))
    }

    private fun applyName(adapter: BluetoothAdapter, name: String) {
        if (name.isBlank()) return
        if (originalName == null) originalName = runCatching { adapter.name }.getOrNull()
        if (adapter.name != name) {
            val ok = runCatching { adapter.setName(name) }.getOrDefault(false)
            Log.d(TAG, "setName($name)=$ok")
        }
    }

    private fun restoreName() {
        val name = originalName ?: return
        val adapter = ctx?.let { adapter(it) }
        if (adapter != null && adapter.name != name) runCatching { adapter.setName(name) }
        originalName = null
    }

    private fun hidService(): BluetoothGattService =
        BluetoothGattService(HID_SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY).apply {
            addCharacteristic(readOnly(HID_INFORMATION, byteArrayOf(0x11, 0x01, 0x00, 0x03)))
            addCharacteristic(readOnly(REPORT_MAP, descriptor))
            addCharacteristic(
                BluetoothGattCharacteristic(
                    PROTOCOL_MODE,
                    BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_WRITE,
                    BluetoothGattCharacteristic.PERMISSION_READ or BluetoothGattCharacteristic.PERMISSION_WRITE,
                ).apply { setValue(byteArrayOf(0x01)) }, // Report protocol mode.
            )
            addCharacteristic(
                BluetoothGattCharacteristic(
                    HID_CONTROL_POINT,
                    BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                    BluetoothGattCharacteristic.PERMISSION_WRITE,
                ),
            )
            addCharacteristic(
                BluetoothGattCharacteristic(
                    REPORT,
                    BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                    BluetoothGattCharacteristic.PERMISSION_READ,
                ).apply {
                    setValue(ByteArray(HidReports.XBOX_BLE_LEN))
                    addDescriptor(
                        BluetoothGattDescriptor(
                            CCCD,
                            BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE,
                        ).apply { value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE },
                    )
                    addDescriptor(
                        BluetoothGattDescriptor(REPORT_REFERENCE, BluetoothGattDescriptor.PERMISSION_READ).apply {
                            value = byteArrayOf(HidReports.XBOX_BLE_REPORT_ID.toByte(), 1) // Report ID 1, input.
                        },
                    )
                }.also { reportChar = it },
            )
            // Xbox output report 3 carries rumble magnitudes. SDL writes this when games vibrate.
            addCharacteristic(
                BluetoothGattCharacteristic(
                    REPORT,
                    BluetoothGattCharacteristic.PROPERTY_WRITE or
                        BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                    BluetoothGattCharacteristic.PERMISSION_WRITE,
                ).apply {
                    addDescriptor(
                        BluetoothGattDescriptor(REPORT_REFERENCE, BluetoothGattDescriptor.PERMISSION_READ).apply {
                            value = byteArrayOf(HidReports.XBOX_RUMBLE_REPORT_ID.toByte(), 2) // Report ID 3, output.
                        },
                    )
                }.also { outputChar = it },
            )
        }

    private fun deviceInformationService(): BluetoothGattService =
        BluetoothGattService(DEVICE_INFORMATION, BluetoothGattService.SERVICE_TYPE_PRIMARY).apply {
            addCharacteristic(readOnly(MANUFACTURER_NAME, "Microsoft".toByteArray()))
            addCharacteristic(readOnly(MODEL_NUMBER, "Xbox Wireless Controller".toByteArray()))
            addCharacteristic(
                readOnly(
                    PNP_ID,
                    // PnP ID is exactly 7 bytes: USB VID source, VID 045E, PID 0B13, version 1.0.
                    byteArrayOf(0x02, 0x5E, 0x04, 0x13, 0x0B, 0x00, 0x01),
                ),
            )
        }

    private fun batteryService(): BluetoothGattService =
        BluetoothGattService(BATTERY_SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY).apply {
            addCharacteristic(readOnly(BATTERY_LEVEL, byteArrayOf(100)))
        }

    private fun readOnly(uuid: UUID, value: ByteArray) =
        BluetoothGattCharacteristic(
            uuid,
            BluetoothGattCharacteristic.PROPERTY_READ,
            BluetoothGattCharacteristic.PERMISSION_READ,
        ).apply { setValue(value) }

    private fun addNextService() {
        if (!wanted || server == null) return
        val service = synchronized(serviceLock) { pendingServices.pollFirst() }
        if (service == null) {
            servicesReady = true
            ctx?.let { adapter(it) }?.let { startAdvertising(it) }
            return
        }
        if (server?.addService(service) != true) fail("Could not add BLE HID GATT service")
    }

    private fun startAdvertising(adapter: BluetoothAdapter) {
        if (!wanted || !servicesReady || server == null) return
        if (advertising || advertisingPending) return
        val advertiser = adapter.bluetoothLeAdvertiser
        if (advertiser == null) {
            fail("BLE advertising is not supported on this phone", BtGamepad.Phase.UNSUPPORTED)
            return
        }
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .setTimeout(0)
            .build()
        val data = AdvertiseData.Builder()
            .addServiceUuid(ParcelUuid(HID_SERVICE))
            .setIncludeDeviceName(false)
            .build()
        val scanResponse = AdvertiseData.Builder()
            .setIncludeDeviceName(true)
            .build()
        advertisingPending = true
        try {
            advertiser.startAdvertising(settings, data, scanResponse, advertiseCallback)
        } catch (t: Throwable) {
            advertisingPending = false
            fail("BLE advertising failed to start: ${t.message}")
        }
    }

    private fun stopAdvertising() {
        val advertiser = ctx?.let { adapter(it) }?.bluetoothLeAdvertiser
        if ((advertising || advertisingPending) && advertiser != null) {
            runCatching { advertiser.stopAdvertising(advertiseCallback) }
        }
        advertising = false
        advertisingPending = false
    }

    @Suppress("DEPRECATION")
    private fun sendNotification(device: BluetoothDevice, report: ByteArray) {
        val s = server ?: return
        val characteristic = reportChar ?: return
        if (!subscribed.contains(device.address)) return
        val ok = if (Build.VERSION.SDK_INT >= 33) {
            s.notifyCharacteristicChanged(device, characteristic, false, report) == BluetoothGatt.GATT_SUCCESS
        } else {
            characteristic.setValue(report)
            s.notifyCharacteristicChanged(device, characteristic, false)
        }
        if (!ok) Log.w(TAG, "BLE report notification failed for ${device.address}")
    }

    /** Vibrates the phone when the host sends an Xbox rumble output report. */
    private fun vibrate(intensity: Int) {
        // Hosts repeat the same rumble report every frame; re-arm a one-shot periodically so
        // continuous in-game rumble keeps the phone buzzing without spamming the vibrator.
        val now = System.currentTimeMillis()
        if (intensity == lastRumble && now - lastVibrateAt < 250L) return
        lastRumble = intensity
        lastVibrateAt = now
        val c = ctx ?: return
        val vibrator = if (Build.VERSION.SDK_INT >= 31) {
            c.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            c.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        } ?: return
        if (intensity <= 0) {
            vibrator.cancel()
            return
        }
        val amplitude = (intensity.coerceIn(0, 100) * 255 / 100).coerceIn(1, 255)
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                vibrator.vibrate(VibrationEffect.createOneShot(350L, amplitude))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(180L)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "vibrate failed", t)
        }
    }

    private fun closeServer() {
        runCatching { server?.close() }
        server = null
        reportChar = null
        outputChar = null
        lastRumble = 0
        lastVibrateAt = 0L
        servicesReady = false
        synchronized(serviceLock) { pendingServices.clear() }
        connected.clear()
        subscribed.clear()
    }

    private fun slice(value: ByteArray?, offset: Int): ByteArray {
        val bytes = value ?: return ByteArray(0)
        if (offset >= bytes.size) return ByteArray(0)
        return bytes.copyOfRange(offset, bytes.size)
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            advertising = true
            advertisingPending = false
            publishReady()
        }

        override fun onStartFailure(errorCode: Int) {
            advertising = false
            advertisingPending = false
            fail("BLE advertising failed (code $errorCode)")
        }
    }

    private val gattCallback = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService?) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                fail("Could not add BLE HID service (status $status)")
                return
            }
            addNextService()
        }

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                connected[device.address] = device
                PadHub.ble.setSink { report -> sendNotification(device, report) }
                publishConnected()
                return
            }
            connected.remove(device.address)
            subscribed.remove(device.address)
            if (connected.isEmpty()) {
                PadHub.ble.setSink(null)
                publishReady()
                ctx?.let { adapter(it) }?.let { startAdvertising(it) }
            } else {
                publishConnected()
            }
        }

        override fun onCharacteristicReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic,
        ) {
            server?.sendResponse(
                device, requestId, BluetoothGatt.GATT_SUCCESS, offset, slice(characteristic.value, offset),
            )
        }

        override fun onDescriptorReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            descriptor: BluetoothGattDescriptor,
        ) {
            server?.sendResponse(
                device, requestId, BluetoothGatt.GATT_SUCCESS, offset, slice(descriptor.value, offset),
            )
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?,
        ) {
            when (characteristic.uuid) {
                PROTOCOL_MODE -> Log.d(TAG, "host set protocol mode=${value?.firstOrNull() ?: -1}")
                HID_CONTROL_POINT -> Log.d(TAG, "host HID control point=${value?.firstOrNull() ?: -1}")
                REPORT -> {
                    HidReports.decodeXboxRumble(value)?.let { rumble ->
                        Log.d(TAG, "rumble lt=${rumble.leftTrigger} rt=${rumble.rightTrigger} strong=${rumble.strong} weak=${rumble.weak}")
                        vibrate(rumble.intensity)
                    }
                }
            }
            if (responseNeeded) {
                server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, null)
            }
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?,
        ) {
            if (descriptor.uuid == CCCD && value?.isNotEmpty() == true) {
                if (value[0].toInt() and 1 != 0) subscribed.add(device.address) else subscribed.remove(device.address)
                Log.d(TAG, "CCCD ${device.address} subscribed=${subscribed.contains(device.address)}")
            }
            if (responseNeeded) {
                server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, null)
            }
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            Log.d(TAG, "MTU $mtu for ${device.address}")
        }
    }
}

private fun shortUuid(short: Int): UUID =
    UUID.fromString(String.format(Locale.US, "0000%04X-0000-1000-8000-00805F9B34FB", short))
