package com.gamepadman.bt

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import com.gamepadman.core.DescriptorStyle
import com.gamepadman.core.HidReports
import com.gamepadman.core.PadHub
import com.gamepadman.layout.Store
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.Executor

/**
 * Turns the phone into a Bluetooth HID gamepad (Android 9+ BluetoothHidDevice API).
 * The host (PC, TV, tablet, another phone) pairs with the phone and sees a standard gamepad.
 */
@SuppressLint("MissingPermission")
object BtGamepad {
    enum class Phase {
        OFF, UNSUPPORTED, NO_PERMISSION, BT_DISABLED, STARTING, READY, CONNECTING, CONNECTED,
        BLE_READY, BLE_CONNECTED, ERROR,
    }

    data class Status(val phase: Phase, val host: String? = null, val message: String? = null)

    private const val TAG = "GamepadManBt"

    private val _status = MutableStateFlow(Status(Phase.OFF))
    val status: StateFlow<Status> = _status

    private val main = Handler(Looper.getMainLooper())
    private val mainExecutor = Executor { main.post(it) }
    private var ctx: Context? = null
    private var hid: BluetoothHidDevice? = null
    private var host: BluetoothDevice? = null
    private var registered = false
    private var registering = false
    private var proxyPending = false
    private var wanted = false
    private var usingBle = false
    private var receiverRegistered = false

    private val descriptor by lazy { HidReports.descriptor(DescriptorStyle.STANDARD, HidReports.BT_REPORT_ID) }

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
            when (state) {
                BluetoothAdapter.STATE_ON -> {
                    Log.d(TAG, "Bluetooth state ON")
                    if (!wanted) return
                    val c = ctx ?: return
                    if (usingBle) {
                        BleHidGamepad.onBluetoothState(true, c)
                        return
                    }
                    closeProxy()
                    start(c)
                }
                BluetoothAdapter.STATE_OFF -> {
                    Log.d(TAG, "Bluetooth state OFF; HID registration is gone")
                    val c = ctx
                    if (usingBle) {
                        BleHidGamepad.onBluetoothState(false, c ?: context)
                        return
                    }
                    registered = false
                    registering = false
                    proxyPending = false
                    host = null
                    PadHub.bluetooth.setSink(null)
                    if (wanted) _status.value = Status(Phase.BT_DISABLED)
                }
            }
        }
    }

    fun hasPermission(c: Context): Boolean =
        Build.VERSION.SDK_INT < 31 ||
            c.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private fun adapter(c: Context): BluetoothAdapter? =
        (c.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    fun isAdapterOn(c: Context): Boolean = runCatching { adapter(c)?.isEnabled == true }.getOrDefault(false)

    /** Call from an Activity's onResume(): Android drops HID registration when the app loses foreground. */
    fun onForeground(c: Context) {
        val app = c.applicationContext
        ctx = app
        if (!wanted) return
        ensureStateReceiver(app)
        if (!hasPermission(app)) {
            _status.value = Status(Phase.NO_PERMISSION)
            return
        }
        if (!isAdapterOn(app)) {
            if (usingBle) BleHidGamepad.onBluetoothState(false, app)
            registered = false
            registering = false
            _status.value = Status(Phase.BT_DISABLED)
            return
        }
        if (usingBle) {
            BleHidGamepad.onForeground(app)
            return
        }
        val h = hid
        if (h == null) {
            if (!proxyPending) start(app)
            return
        }
        if (registered) publishReady() else if (!registering) {
            Log.d(TAG, "Foreground resume: re-registering HID app")
            register()
        }
    }

    /** Force the BLE HID fallback even if this phone also has the Classic HID device profile. */
    fun startBle(c: Context) {
        val app = c.applicationContext
        ctx = app
        wanted = true
        ensureStateReceiver(app)
        if (!hasPermission(app)) {
            _status.value = Status(Phase.NO_PERMISSION)
            return
        }
        if (!isAdapterOn(app)) {
            _status.value = Status(Phase.BT_DISABLED)
            return
        }
        closeProxy()
        usingBle = true
        BleHidGamepad.start(app, Store.bleName) { s -> _status.value = s }
    }

    fun start(c: Context) {
        val app = c.applicationContext
        ctx = app
        wanted = true
        ensureStateReceiver(app)
        if (!hasPermission(app)) {
            _status.value = Status(Phase.NO_PERMISSION)
            return
        }
        val ad = adapter(app)
        if (ad == null) {
            _status.value = Status(Phase.UNSUPPORTED, message = "This device has no Bluetooth")
            return
        }
        if (!ad.isEnabled) {
            registered = false
            registering = false
            proxyPending = false
            _status.value = Status(Phase.BT_DISABLED)
            return
        }
        if (usingBle) {
            BleHidGamepad.start(app, Store.bleName) { s -> _status.value = s }
            return
        }
        if (hid != null) {
            if (registered) publishReady() else if (!registering) register()
            return
        }
        if (proxyPending) return
        _status.value = Status(Phase.STARTING)
        proxyPending = true
        val ok = try {
            ad.getProfileProxy(app, listener, BluetoothProfile.HID_DEVICE)
        } catch (t: Throwable) {
            Log.w(TAG, "getProfileProxy failed", t)
            false
        }
        Log.d(TAG, "getProfileProxy(HID_DEVICE) returned $ok")
        if (!ok) {
            proxyPending = false
            fallbackToBle(app, "HID_DEVICE proxy was rejected")
            return
        }
        main.postDelayed({
            if (wanted && proxyPending && hid == null) {
                proxyPending = false
                fallbackToBle(app, "HID profile service never connected")
            }
        }, 5000)
    }

    fun stop() {
        wanted = false
        Log.d(TAG, "stop")
        BleHidGamepad.stop()
        usingBle = false
        PadHub.bluetooth.setSink(null)
        val h = hid
        val c = ctx
        try {
            host?.let { h?.disconnect(it) }
            if (registered) h?.unregisterApp()
        } catch (t: Throwable) {
            Log.w(TAG, "stop failed", t)
        }
        closeProxy()
        unregisterStateReceiver(c)
        _status.value = Status(Phase.OFF)
    }

    fun bondedDevices(c: Context): List<BluetoothDevice> = try {
        if (!hasPermission(c)) emptyList() else adapter(c)?.bondedDevices?.toList()?.sortedBy { it.name ?: it.address }.orEmpty()
    } catch (_: Throwable) {
        emptyList()
    }

    fun connect(device: BluetoothDevice) {
        if (usingBle) {
            _status.value = Status(Phase.BLE_READY, message = "With BLE HID the host starts the connection")
            return
        }
        val h = hid
        if (h == null || !registered) {
            _status.value = Status(Phase.ERROR, message = "HID controller is not ready yet; wait for Ready")
            Log.w(TAG, "connect ignored: hid=${h != null} registered=$registered")
            return
        }
        _status.value = Status(Phase.CONNECTING, device.name ?: device.address)
        try {
            host?.takeIf { it != device }?.let { h.disconnect(it) }
            if (!h.connect(device)) _status.value = Status(Phase.ERROR, message = "Connection request was rejected")
        } catch (t: Throwable) {
            _status.value = Status(Phase.ERROR, message = t.message)
        }
    }

    fun disconnect() {
        if (usingBle) {
            BleHidGamepad.disconnect()
            return
        }
        val h = hid ?: return
        host?.let { runCatching { h.disconnect(it) } }
    }

    private val listener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile?) {
            if (profile != BluetoothProfile.HID_DEVICE) return
            proxyPending = false
            hid = proxy as? BluetoothHidDevice
            Log.d(TAG, "HID profile connected: ${hid != null}")
            if (hid == null) {
                ctx?.let { fallbackToBle(it, "HID_DEVICE proxy was empty") }
                    ?: run { _status.value = Status(Phase.UNSUPPORTED, message = "Bluetooth HID device profile is not available on this phone") }
                return
            }
            if (!wanted) {
                stop()
                return
            }
            register()
        }

        override fun onServiceDisconnected(profile: Int) {
            if (profile != BluetoothProfile.HID_DEVICE) return
            proxyPending = false
            hid = null
            registered = false
            registering = false
            host = null
            PadHub.bluetooth.setSink(null)
            if (wanted) _status.value = Status(Phase.ERROR, message = "Bluetooth service stopped")
        }
    }

    private fun register() {
        val h = hid ?: return
        if (registered || registering) return
        registering = true
        _status.value = Status(Phase.STARTING)
        val sdp = BluetoothHidDeviceAppSdpSettings(
            Store.btName, "Gamepad", "GamepadMan",
            (BluetoothHidDevice.SUBCLASS1_NONE.toInt() or BluetoothHidDevice.SUBCLASS2_GAMEPAD.toInt()).toByte(),
            descriptor,
        )
        Log.d(TAG, "registerApp name=${Store.btName} subclass=0x02")
        val ok = try {
            h.registerApp(sdp, null, null, mainExecutor, callback)
        } catch (t: Throwable) {
            registering = false
            Log.w(TAG, "registerApp threw", t)
            ctx?.let { fallbackToBle(it, "registerApp threw: ${t.message}") }
                ?: run { _status.value = Status(Phase.ERROR, message = t.message) }
            return
        }
        if (!ok) {
            registering = false
            Log.w(TAG, "registerApp returned false")
            ctx?.let { fallbackToBle(it, "registerApp was rejected") }
                ?: run { _status.value = Status(Phase.ERROR, message = "Bluetooth HID registration was rejected") }
        }
    }

    private fun publishReady() {
        val h = host
        _status.value = if (h != null) Status(Phase.CONNECTED, h.name ?: h.address) else Status(Phase.READY)
    }

    private fun ensureStateReceiver(c: Context) {
        if (receiverRegistered) return
        val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
        runCatching {
            ContextCompat.registerReceiver(c, stateReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
            receiverRegistered = true
        }.onFailure { Log.w(TAG, "Could not register Bluetooth state receiver", it) }
    }

    private fun unregisterStateReceiver(c: Context?) {
        if (!receiverRegistered || c == null) return
        runCatching { c.unregisterReceiver(stateReceiver) }
            .onFailure { Log.w(TAG, "Could not unregister Bluetooth state receiver", it) }
        receiverRegistered = false
    }

    private fun closeProxy() {
        val h = hid
        val c = ctx
        if (h != null && c != null) runCatching { adapter(c)?.closeProfileProxy(BluetoothProfile.HID_DEVICE, h) }
        hid = null
        host = null
        registered = false
        registering = false
        proxyPending = false
        PadHub.bluetooth.setSink(null)
    }

    private fun fallbackToBle(c: Context, reason: String) {
        if (usingBle) return
        Log.w(TAG, "Classic HID unavailable ($reason); falling back to BLE HID")
        closeProxy()
        usingBle = true
        BleHidGamepad.start(c, Store.bleName) { s -> _status.value = s }
    }

    private val callback = object : BluetoothHidDevice.Callback() {
        override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, registered: Boolean) {
            Log.d(TAG, "onAppStatusChanged registered=$registered plugged=${pluggedDevice?.address}")
            this@BtGamepad.registered = registered
            registering = false
            if (!registered) {
                PadHub.bluetooth.setSink(null)
                if (wanted) {
                    _status.value = Status(Phase.ERROR, message = "HID registration was lost; reopen GamepadMan to retry")
                    val c = ctx
                    if (c != null && isAdapterOn(c)) {
                        main.postDelayed({
                            if (wanted && !this@BtGamepad.registered && !registering && hid != null) {
                                Log.d(TAG, "Retrying HID registration after loss")
                                register()
                            }
                        }, 500)
                    }
                }
                return
            }
            publishReady()
            // Reconnect to the last host automatically.
            val c = ctx ?: return
            val target = pluggedDevice ?: Store.btLastHost?.let { addr ->
                bondedDevices(c).firstOrNull { it.address == addr }
            }
            if (target != null && host == null) connect(target)
        }

        override fun onConnectionStateChanged(device: BluetoothDevice, state: Int) {
            Log.d(TAG, "onConnectionStateChanged state=$state device=${device.address}")
            when (state) {
                BluetoothProfile.STATE_CONNECTED -> {
                    host = device
                    Store.btLastHost = device.address
                    val h = hid
                    if (h != null) PadHub.bluetooth.setSink { r ->
                        if (!h.sendReport(device, HidReports.BT_REPORT_ID, r)) Log.w(TAG, "sendReport failed")
                    }
                    publishReady()
                }
                BluetoothProfile.STATE_CONNECTING -> _status.value = Status(Phase.CONNECTING, device.name ?: device.address)
                BluetoothProfile.STATE_DISCONNECTED -> {
                    if (host == device || host == null) {
                        host = null
                        PadHub.bluetooth.setSink(null)
                        if (wanted && registered) publishReady()
                    }
                }
            }
        }

        override fun onGetReport(device: BluetoothDevice, type: Byte, id: Byte, bufferSize: Int) {
            val h = hid ?: return
            if (type == BluetoothHidDevice.REPORT_TYPE_INPUT) {
                h.replyReport(device, type, HidReports.BT_REPORT_ID.toByte(), PadHub.bluetooth.currentReport())
            } else {
                h.reportError(device, BluetoothHidDevice.ERROR_RSP_UNSUPPORTED_REQ)
            }
        }

        override fun onSetReport(device: BluetoothDevice, type: Byte, id: Byte, data: ByteArray?) {
            hid?.reportError(device, BluetoothHidDevice.ERROR_RSP_SUCCESS)
        }

        override fun onVirtualCableUnplug(device: BluetoothDevice) {
            if (host == device) { host = null; PadHub.bluetooth.setSink(null); publishReady() }
        }
    }
}
