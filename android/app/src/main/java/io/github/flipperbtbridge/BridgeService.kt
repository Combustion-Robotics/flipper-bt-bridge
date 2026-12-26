package io.github.flipperbtbridge

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import java.io.IOException

const val PORT = 8765
private const val CHANNEL = "bridge"
private const val CONNECT_TRIES = 3
private const val CONNECT_TIMEOUT_MS = 15_000L

/** Keeps the TCP server alive in the background. Connects to the Flipper only while a client is connected. */
class BridgeService : Service() {
    companion object {
        const val EXTRA_ADDRESS = "address"
        @Volatile var status = "Stopped"
        @Volatile var running = false

        fun token(context: Context): String {
            val prefs = context.getSharedPreferences("bridge", Context.MODE_PRIVATE)
            return prefs.getString("token", null)
                ?: randomHex().also { prefs.edit().putString("token", it).apply() }
        }
    }

    private var server: BridgeServer? = null
    @Volatile private var destroyed = false

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(1, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        val address = intent?.getStringExtra(EXTRA_ADDRESS)
        if (server == null && address != null) {
            val device = getSystemService(BluetoothManager::class.java).adapter.getRemoteDevice(address)
            try {
                server = BridgeServer(token(this), PORT, { status = it }) { onData, onLost ->
                    connect(device, onData, onLost)
                }.also { it.start() }
                running = true
            } catch (e: IOException) {
                status = "Cannot open port $PORT: ${e.message}"
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        destroyed = true
        if (server != null) status = "Stopped"
        server?.stop()
        running = false
    }

    /** Android often drops the first BLE connection attempt, so try a few times. */
    @SuppressLint("MissingPermission")
    private fun connect(device: BluetoothDevice, onData: (ByteArray) -> Unit, onLost: () -> Unit): Link {
        if (!getSystemService(BluetoothManager::class.java).adapter.isEnabled) throw IOException("Bluetooth is off")
        if (device.bondState != BluetoothDevice.BOND_BONDED) throw IOException("the Flipper is not paired")
        var last: IOException? = null
        repeat(CONNECT_TRIES) {
            if (destroyed) throw IOException("stopped")
            val link = BleLink(this, device, onData, onLost)
            try {
                link.open(CONNECT_TIMEOUT_MS)
                return link
            } catch (e: IOException) {
                last = e
                Thread.sleep(500)
            }
        }
        throw last!!
    }

    private fun notification(): Notification {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "Bridge", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Flipper Bridge is running")
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }
}
