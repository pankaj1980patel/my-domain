package com.mydomain.android

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.provider.Settings
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * This phone's paired Bluetooth devices, for your computers: listed in the
 * status (`bt_devices`: id = address, name, kind, connected) and connected
 * or disconnected from there (`bt_connect` / `bt_disconnect {id}`).
 *
 * Android 11+ keeps connecting a device to system apps, so the
 * Accessibility helper does it the way you would: Bluetooth settings, a tap
 * on the device (and on the "Disconnect" it asks), back. Without the helper
 * (or while the phone is locked), Bluetooth settings open for you to tap.
 */
object BtDevices {
    private const val TAG = "mydomain_bt"

    /** Addresses connected right now, as far as Android told us (links up
     *  and down since the app started, and the audio profiles' lists). */
    private val linked = ConcurrentHashMap.newKeySet<String>()
    private val profiles = ConcurrentHashMap<Int, BluetoothProfile>()
    private var receiver: BroadcastReceiver? = null

    private fun adapter(ctx: Context): BluetoothAdapter? =
        ctx.applicationContext.getSystemService(BluetoothManager::class.java)?.adapter

    /** Watch devices connecting and going (NetService.onCreate). */
    fun init(ctx: Context) {
        val app = ctx.applicationContext
        if (receiver != null) return
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                @Suppress("DEPRECATION")
                val dev = i.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                val addr = runCatching { dev?.address }.getOrNull()
                when (i.action) {
                    BluetoothDevice.ACTION_ACL_CONNECTED -> addr?.let { linked += it }
                    BluetoothDevice.ACTION_ACL_DISCONNECTED -> addr?.let { linked -= it }
                    BluetoothAdapter.ACTION_STATE_CHANGED -> linked.clear()
                }
                Controls.onChange()
            }
        }
        val f = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
        }
        runCatching { app.registerReceiver(r, f) }
            .onSuccess { receiver = r }
            .onFailure { Log.w(TAG, "can't watch Bluetooth devices: $it") }
        // Who is connected already: the audio profiles say.
        val a = adapter(app) ?: return
        for (p in listOf(BluetoothProfile.A2DP, BluetoothProfile.HEADSET, LE_AUDIO, HID_HOST)) {
            runCatching {
                a.getProfileProxy(app, object : BluetoothProfile.ServiceListener {
                    override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                        profiles[profile] = proxy
                        Controls.onChange()
                    }
                    override fun onServiceDisconnected(profile: Int) {
                        profiles.remove(profile)
                    }
                }, p)
            }
        }
    }

    fun stop(ctx: Context) {
        receiver?.let { runCatching { ctx.applicationContext.unregisterReceiver(it) } }
        receiver = null
        val a = adapter(ctx)
        profiles.forEach { (p, proxy) -> runCatching { a?.closeProfileProxy(p, proxy) } }
        profiles.clear()
    }

    /** Can it list (and so offer) its devices: Bluetooth here, readable. */
    fun available(ctx: Context): Boolean = runCatching { adapter(ctx)?.bondedDevices != null }.getOrDefault(false)

    fun isConnected(dev: BluetoothDevice): Boolean {
        // A hidden but long-standing call; refused on some builds.
        runCatching { dev.javaClass.getMethod("isConnected").invoke(dev) as? Boolean }.getOrNull()?.let { return it }
        val addr = runCatching { dev.address }.getOrNull() ?: return false
        if (addr in linked) return true
        return profiles.values.any { p -> runCatching { p.connectedDevices.any { it.address == addr } }.getOrDefault(false) }
    }

    private fun kindOf(dev: BluetoothDevice): String =
        when (runCatching { dev.bluetoothClass?.majorDeviceClass }.getOrNull()) {
            BluetoothClass.Device.Major.AUDIO_VIDEO -> "audio"
            BluetoothClass.Device.Major.PHONE -> "phone"
            BluetoothClass.Device.Major.COMPUTER -> "computer"
            BluetoothClass.Device.Major.PERIPHERAL -> "input"
            BluetoothClass.Device.Major.WEARABLE -> "wearable"
            else -> "other"
        }

    private fun nameOf(dev: BluetoothDevice): String =
        runCatching { dev.alias }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: runCatching { dev.name }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: dev.address

    /** `bt_devices` into the status. */
    fun state(ctx: Context, o: JSONObject) {
        val a = adapter(ctx) ?: return
        val bonded = runCatching { a.bondedDevices }.getOrNull() ?: return
        val on = runCatching { a.isEnabled }.getOrDefault(false)
        val list = JSONArray()
        for (d in bonded.sortedBy { nameOf(it).lowercase() }) {
            list.put(
                JSONObject()
                    .put("id", d.address.lowercase())
                    .put("name", nameOf(d))
                    .put("kind", kindOf(d))
                    .put("connected", on && isConnected(d)),
            )
        }
        o.put("bt_devices", list)
    }

    /** Connect or disconnect paired device [id] (its address). False when
     *  it isn't one of this phone's paired devices. */
    fun setConnected(ctx: Context, fromName: String, id: String, on: Boolean): Boolean {
        val app = ctx.applicationContext
        val a = adapter(app) ?: return false
        val dev = runCatching { a.bondedDevices }.getOrNull()?.firstOrNull { it.address.equals(id, ignoreCase = true) }
            ?: return false.also { Log.w(TAG, "$fromName: $id isn't paired here") }
        val name = nameOf(dev)
        Log.i(TAG, "$fromName: ${if (on) "connect" else "disconnect"} $name")
        if (isConnected(dev) == on) return true
        if (on && runCatching { a.isEnabled }.getOrDefault(false).not()) {
            Log.w(TAG, "Bluetooth is off")
            return false
        }
        val settings = Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
        PhoneHelper.instance?.takeIf { PhoneHelper.ready(app) }?.let { helper ->
            helper.tapBtDevice(name, on, settings, { isConnected(dev) }) { ok ->
                Log.i(TAG, "$name by Accessibility: $ok")
                Controls.onChange()
            }
            return true
        }
        SecureMode.blocked(app, fromName)
        val title = app.getString(if (on) R.string.bt_connect_title else R.string.bt_disconnect_title, fromName, name)
        DeviceActions.startOrNotify(app, settings, title, app.getString(R.string.bt_body))
        return true
    }

    /** BluetoothProfile.LE_AUDIO (API 33) and HID_HOST (hidden), by number. */
    private const val LE_AUDIO = 22
    private const val HID_HOST = 4
}
