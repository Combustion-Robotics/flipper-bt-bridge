package io.github.flipperbtbridge

import android.Manifest.permission.BLUETOOTH_CONNECT
import android.Manifest.permission.POST_NOTIFICATIONS
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.PersistableBundle
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    private var devices = emptyList<BluetoothDevice>()
    private lateinit var picker: Spinner
    private lateinit var toggle: Button
    private lateinit var statusText: TextView

    private val refresh = object : Runnable {
        override fun run() {
            statusText.text = BridgeService.status
            toggle.text = if (BridgeService.running) "Stop" else "Start"
            picker.isEnabled = !BridgeService.running
            statusText.postDelayed(this, 500)
        }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        picker = Spinner(this)
        toggle = Button(this).apply { setOnClickListener { startOrStop() } }
        statusText = TextView(this).apply { textSize = 18f }
        val copy = Button(this).apply { text = "Copy token"; setOnClickListener { copyToken() } }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 48, 48, 48)
            listOf(picker, toggle, copy, statusText).forEach { addView(it) }
        })
        requestPermissions(arrayOf(BLUETOOTH_CONNECT, POST_NOTIFICATIONS), 0)
    }

    override fun onResume() {
        super.onResume()
        loadDevices()
        refresh.run()
    }

    override fun onPause() {
        super.onPause()
        statusText.removeCallbacks(refresh)
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) = loadDevices()

    /** Lists paired devices, Flippers (address prefix 80:E1:26) first. */
    @SuppressLint("MissingPermission")
    private fun loadDevices() {
        if (checkSelfPermission(BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) return
        val selected = devices.getOrNull(picker.selectedItemPosition)
        devices = getSystemService(BluetoothManager::class.java).adapter.bondedDevices
            .sortedByDescending { it.address.startsWith("80:E1:26") }
        picker.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, devices.map { it.name ?: "Unnamed device" }
        )
        devices.indexOf(selected).takeIf { it >= 0 }?.let { picker.setSelection(it) }
    }

    private fun startOrStop() {
        val intent = Intent(this, BridgeService::class.java)
        if (BridgeService.running) {
            stopService(intent)
            return
        }
        val device = devices.getOrNull(picker.selectedItemPosition)
        if (device == null) {
            toast("Allow Bluetooth and pair the Flipper in Android settings first")
            return
        }
        startForegroundService(intent.putExtra(BridgeService.EXTRA_ADDRESS, device.address))
    }

    private fun copyToken() {
        val clip = ClipData.newPlainText("token", BridgeService.token(this))
        // Hides the token in Android's clipboard preview.
        clip.description.extras = PersistableBundle().apply {
            putBoolean("android.content.extra.IS_SENSITIVE", true)
        }
        getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
        toast("Token copied")
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()
}
