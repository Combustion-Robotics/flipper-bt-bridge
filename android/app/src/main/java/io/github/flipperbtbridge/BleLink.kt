package io.github.flipperbtbridge

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.content.Context
import java.io.IOException
import java.nio.ByteBuffer
import java.util.UUID

// UUIDs and flow control follow the official Flipper Android app (MIT, see NOTICE).
private val SERIAL_SERVICE = UUID.fromString("8fe5b3d5-2e7f-4a98-2a48-7acc60fe0000")
private val FROM_FLIPPER = UUID.fromString("19ed82ae-ed21-4c9d-4145-228e61fe0000")
private val TO_FLIPPER = UUID.fromString("19ed82ae-ed21-4c9d-4145-228e62fe0000")
private val FLOW_CONTROL = UUID.fromString("19ed82ae-ed21-4c9d-4145-228e63fe0000")
private val CLIENT_CONFIG = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

private const val MAX_CHUNK = 411 // the Flipper's largest MTU (414) minus 3
private const val WRITE_TIMEOUT_MS = 30_000L

/**
 * BLE serial link to a paired Flipper.
 *
 * Android runs one GATT operation at a time, so setup is a chain of callbacks:
 * connect, MTU, services, subscribe to data, subscribe to flow control, read flow control.
 *
 * Uses the GATT calls deprecated in Android 13: they still work there and are the only ones on 12.
 */
@SuppressLint("MissingPermission") // MainActivity asks for it before the service starts
@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
class BleLink(
    private val context: Context,
    private val device: BluetoothDevice,
    private val onData: (ByteArray) -> Unit,
    private val onLost: () -> Unit,
) : BluetoothGattCallback(), Link {
    private val lock = Object()
    private var gatt: BluetoothGatt? = null
    private var error: String? = null
    private var chunk = 20
    private var credits = 0 // bytes the Flipper can still take
    private var writing = false
    private var setupDone = false
    private var opened = false // from here on a lost link is reported through onLost

    fun open(timeoutMs: Long) {
        gatt = device.connectGatt(context, false, this, BluetoothDevice.TRANSPORT_LE)
        try {
            waitUntil(timeoutMs, "no answer from the Flipper (Bluetooth on? official app closed?)") {
                opened = setupDone && credits > 0
                opened
            }
        } catch (e: IOException) {
            close()
            throw e
        }
    }

    override fun write(data: ByteArray) {
        var pos = 0
        while (pos < data.size) {
            waitUntil(WRITE_TIMEOUT_MS, "the Flipper stopped accepting data") { credits > 0 }
            val n = synchronized(lock) {
                // Count before writing: the refill can arrive before the write is confirmed.
                minOf(data.size - pos, credits, chunk).also { credits -= it; writing = true }
            }
            val g = gatt ?: throw IOException("closed")
            val char = g.getService(SERIAL_SERVICE).getCharacteristic(TO_FLIPPER)
            char.value = data.copyOfRange(pos, pos + n)
            char.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            if (!g.writeCharacteristic(char)) throw IOException("Bluetooth write failed")
            waitUntil(WRITE_TIMEOUT_MS, "Bluetooth write timed out") { !writing }
            pos += n
        }
    }

    override fun close() {
        gatt?.disconnect()
        gatt?.close()
        gatt = null
    }

    private fun waitUntil(timeoutMs: Long, timeoutError: String, done: () -> Boolean) = synchronized(lock) {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        while (true) {
            error?.let { throw IOException(it) }
            if (done()) break
            val left = (end - System.nanoTime()) / 1_000_000
            if (left <= 0) throw IOException(timeoutError)
            lock.wait(left)
        }
    }

    private fun update(change: () -> Unit) = synchronized(lock) { change(); lock.notifyAll() }

    private fun fail(reason: String) {
        val wasOpen = synchronized(lock) {
            if (error == null) error = reason
            lock.notifyAll()
            opened
        }
        if (wasOpen) onLost()
    }

    private fun check(ok: Boolean, step: String) {
        if (!ok) fail("Bluetooth setup failed: $step")
    }

    private fun subscribe(g: BluetoothGatt, uuid: UUID, value: ByteArray): Boolean {
        val char = g.getService(SERIAL_SERVICE)?.getCharacteristic(uuid) ?: return false
        val config = char.getDescriptor(CLIENT_CONFIG) ?: return false
        config.value = value
        return g.setCharacteristicNotification(char, true) && g.writeDescriptor(config)
    }

    // ---- setup chain

    override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
        if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
            check(g.requestMtu(517), "MTU")
        } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
            fail("the Flipper disconnected (status $status)")
        }
    }

    override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
        if (status != BluetoothGatt.GATT_SUCCESS) return check(false, "MTU")
        chunk = minOf(mtu - 3, MAX_CHUNK)
        check(g.discoverServices(), "service discovery")
    }

    override fun onServicesDiscovered(g: BluetoothGatt, status: Int) =
        check(subscribe(g, FROM_FLIPPER, BluetoothGattDescriptor.ENABLE_INDICATION_VALUE), "Flipper serial service")

    override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
        val char = descriptor.characteristic
        if (status != BluetoothGatt.GATT_SUCCESS) {
            check(false, "subscribe, status $status (try pairing the Flipper again)")
        } else if (char.uuid == FROM_FLIPPER) {
            check(subscribe(g, FLOW_CONTROL, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE), "flow control")
        } else {
            check(g.readCharacteristic(char), "flow control read")
        }
    }

    override fun onCharacteristicRead(g: BluetoothGatt, char: BluetoothGattCharacteristic, status: Int) {
        if (status != BluetoothGatt.GATT_SUCCESS) return check(false, "flow control read, status $status")
        update {
            if (credits == 0) credits = readCredits(char) // else a notification was faster
            setupDone = true
        }
    }

    // ---- running link

    override fun onCharacteristicChanged(g: BluetoothGatt, char: BluetoothGattCharacteristic) {
        if (char.uuid == FROM_FLIPPER) onData(char.value) else update { credits = readCredits(char) }
    }

    override fun onCharacteristicWrite(g: BluetoothGatt, char: BluetoothGattCharacteristic, status: Int) {
        if (status == BluetoothGatt.GATT_SUCCESS) update { writing = false } else fail("Bluetooth write failed ($status)")
    }

    private fun readCredits(char: BluetoothGattCharacteristic): Int {
        val value = char.value ?: return 0
        return if (value.size >= 4) ByteBuffer.wrap(value).int else 0
    }
}
