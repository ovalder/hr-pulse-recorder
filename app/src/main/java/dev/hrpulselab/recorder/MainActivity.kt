package dev.hrpulselab.recorder

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.*
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelUuid
import android.view.View
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import java.util.*

class MainActivity : AppCompatActivity() {

    private var service: RecordingService? = null
    private var bound = false

    private lateinit var txtModeLabel: TextView
    private lateinit var txtTimer: TextView
    private lateinit var txtStatus: TextView
    private lateinit var btnStartPause: Button
    private lateinit var btnStopSave: Button
    private lateinit var sensorContainer: LinearLayout
    private lateinit var breathChart: BreathChartView

    private val cardViews = mutableMapOf<SlotId, SensorCardRefs>()

    private data class SensorCardRefs(
        val statusText: TextView,
        val bpmText: TextView,
        val metaText: TextView,
        val btnConnect: Button,
        val btnEcg: Button?
    )

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val svc = (binder as RecordingService.LocalBinder).getService()
            service = svc
            bound = true
            lifecycleScope.launch {
                svc.uiState.collect { snap -> render(snap) }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            bound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        txtModeLabel = findViewById(R.id.txtModeLabel)
        txtTimer = findViewById(R.id.txtTimer)
        txtStatus = findViewById(R.id.txtStatus)
        btnStartPause = findViewById(R.id.btnStartPause)
        btnStopSave = findViewById(R.id.btnStopSave)
        sensorContainer = findViewById(R.id.sensorContainer)
        breathChart = findViewById(R.id.breathChart)

        buildSensorCards()
        ensurePermissions()

        btnStartPause.setOnClickListener {
            val svc = service ?: return@setOnClickListener
            when (svc.uiState.value.mode) {
                RecordingMode.RECORDING -> svc.pauseRecording()
                RecordingMode.PAUSED -> svc.startOrResumeRecording()
                RecordingMode.READY -> showStartRecordingDialog()
            }
        }

        btnStopSave.setOnClickListener { showStopSaveDialog() }
        findViewById<Button>(R.id.btnMarkClimb).setOnClickListener { service?.addMarker("Sprint") }
        findViewById<Button>(R.id.btnMarkRest).setOnClickListener { service?.addMarker("Rest") }
        findViewById<Button>(R.id.btnReset).setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Reset Session?")
                .setMessage("Clears recorded samples and resets timer to 00:00. Sensors stay connected and NOT recording.")
                .setPositiveButton("Reset") { _, _ -> service?.resetSession() }
                .setNegativeButton("Cancel", null)
                .show()
        }

        val svcIntent = Intent(this, RecordingService::class.java)
        ContextCompat.startForegroundService(this, svcIntent)
        bindService(svcIntent, conn, Context.BIND_AUTO_CREATE)
    }

    override fun onDestroy() {
        if (bound) {
            unbindService(conn)
            bound = false
        }
        super.onDestroy()
    }

    private fun buildSensorCards() {
        sensorContainer.removeAllViews()
        SlotId.entries.forEach { slot ->
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.parseColor("#111827"))
                val pad = dp(14)
                setPadding(pad, pad, pad, pad)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(10) }
            }

            // Accent strip
            card.addView(View(this).apply {
                setBackgroundColor(Color.parseColor(slot.colorHex))
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(3))
                    .apply { bottomMargin = dp(8) }
            })

            val topRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            val title = TextView(this).apply {
                text = when {
                    slot.isSpp -> "${slot.displayName} (SPP)"
                    slot.isBreathSensor -> "${slot.displayName} (BLE NUS)"
                    else -> "${slot.displayName} (BLE)"
                }
                setTextColor(Color.parseColor(slot.colorHex))
                textSize = 16f
                typeface = Typeface.DEFAULT_BOLD
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val statusText = TextView(this).apply {
                text = "Disconnected"
                setTextColor(Color.parseColor("#94A3B8"))
                textSize = 12f
            }
            topRow.addView(title)
            topRow.addView(statusText)
            card.addView(topRow)

            val bpmRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(6); bottomMargin = dp(6) }
            }
            val bpmText = TextView(this).apply {
                text = if (slot.isBreathSensor) "-- BRPM" else "-- BPM"
                setTextColor(Color.parseColor("#F8FAFC"))
                textSize = 28f
                typeface = Typeface.DEFAULT_BOLD
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val metaText = TextView(this).apply {
                text = "0 pts"
                setTextColor(Color.parseColor("#94A3B8"))
                textSize = 12f
            }
            bpmRow.addView(bpmText)
            bpmRow.addView(metaText)
            card.addView(bpmRow)

            val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val btnConnect = Button(this).apply {
                text = if (slot.isSpp) "Pick R6 Pro (Paired)" else "Connect BLE"
                isAllCaps = false
                setBackgroundColor(Color.parseColor("#1E293B"))
                setTextColor(Color.parseColor("#F1F5F9"))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener {
                    val st = service?.uiState?.value?.sensors?.get(slot)
                    if (st?.connected == true) {
                        service?.disconnectDevice(slot)
                    } else if (slot.isSpp) {
                        showPairedSppPicker(slot)
                    } else {
                        showBlePicker(slot)
                    }
                }
            }
            btnRow.addView(btnConnect)

            var btnEcg: Button? = null
            if (slot == SlotId.POLAR) {
                btnEcg = Button(this).apply {
                    text = "⚡ ECG"
                    isAllCaps = false
                    visibility = View.GONE
                    setBackgroundColor(Color.parseColor("#312E81"))
                    setTextColor(Color.WHITE)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { leftMargin = dp(8) }
                    setOnClickListener {
                        val cur = service?.uiState?.value?.sensors?.get(slot)?.ecgStreaming == true
                        service?.togglePolarEcg(!cur)
                    }
                }
                btnRow.addView(btnEcg)
            }
            card.addView(btnRow)

            sensorContainer.addView(card)
            cardViews[slot] = SensorCardRefs(statusText, bpmText, metaText, btnConnect, btnEcg)
        }
    }

    private fun render(snap: RecorderSnapshot) {
        val sec = maxOf(0, snap.elapsedSec.toInt())
        val h = sec / 3600
        val m = (sec % 3600) / 60
        val rem = sec % 60
        txtTimer.text = if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, rem)
        else String.format(Locale.US, "%02d:%02d", m, rem)
        txtStatus.text = snap.statusMessage
        breathChart.updateData(snap.relativeWave, snap.brpmSeries)

        when (snap.mode) {
            RecordingMode.READY -> {
                txtModeLabel.text = "READY"
                txtModeLabel.setTextColor(Color.parseColor("#38BDF8"))
                btnStartPause.text = "● Start Recording"
                btnStartPause.backgroundTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#0284C7"))
                btnStopSave.visibility = View.GONE
            }
            RecordingMode.RECORDING -> {
                txtModeLabel.text = "RECORDING (SCREEN OFF OK)"
                txtModeLabel.setTextColor(Color.parseColor("#F43F5E"))
                btnStartPause.text = "❚❚ Pause"
                btnStartPause.backgroundTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#BE123C"))
                btnStopSave.visibility = View.GONE
            }
            RecordingMode.PAUSED -> {
                txtModeLabel.text = "PAUSED"
                txtModeLabel.setTextColor(Color.parseColor("#FACC15"))
                btnStartPause.text = "● Resume"
                btnStartPause.backgroundTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#0284C7"))
                btnStopSave.visibility = View.VISIBLE
            }
        }

        SlotId.entries.forEach { slot ->
            val st = snap.sensors[slot] ?: return@forEach
            val refs = cardViews[slot] ?: return@forEach
            refs.statusText.text = st.status
            refs.statusText.setTextColor(Color.parseColor(if (st.connected) "#34D399" else "#94A3B8"))
            refs.bpmText.text = if (slot.isBreathSensor) {
                st.latestBrpm?.let { String.format(Locale.US, "%.1f BRPM", it) } ?: "-- BRPM"
            } else {
                st.latestBpm?.let { "$it BPM" } ?: "-- BPM"
            }
            val bits = mutableListOf("${st.packetCount} pts")
            st.batteryPct?.let { bits.add("🔋$it%") }
            st.latestRrMs?.let { bits.add("RR ${it.toInt()}ms") }
            if (slot.isBreathSensor && st.latestInhaleSec != null && st.latestExhaleSec != null) {
                val pIn = st.latestPauseInSec ?: 0.0
                val pOut = st.latestPauseOutSec ?: 0.0
                bits.add(String.format(Locale.US, "In %.1f·H %.1f·Out %.1f·H %.1f s", st.latestInhaleSec, pIn, st.latestExhaleSec, pOut))
            }
            st.latestRawStretch?.let { bits.add("raw ${it.toInt()}") }
            if (slot == SlotId.PICO_BREATH && snap.picoRawSampleCount > 0) bits.add("50Hz ${snap.picoRawSampleCount}")
            if (slot == SlotId.POLAR && snap.ecgSampleCount > 0) bits.add("ECG ${snap.ecgSampleCount}")
            refs.metaText.text = bits.joinToString(" · ")
            refs.btnConnect.text = if (st.connected) "Disconnect" else if (slot.isSpp) "Pick R6 Pro (Paired)" else "Connect BLE"
            refs.btnEcg?.apply {
                visibility = if (st.connected && st.supportsEcg) View.VISIBLE else View.GONE
                text = if (st.ecgStreaming) "Stop ECG" else "⚡ ECG"
            }
        }
    }

    private fun showStartRecordingDialog() {
        val svc = service ?: return
        val input = EditText(this).apply {
            hint = "Session name (optional, e.g. Bike Ride #2)"
            setText(svc.uiState.value.sessionName)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
        }
        val chkEcg = CheckBox(this).apply {
            text = "Record Polar H10 130 Hz Raw ECG"
            isChecked = true
            setTextColor(Color.WHITE)
        }
        val chkPicoRaw = CheckBox(this).apply {
            text = "Record Pico Plus 50 Hz Raw Resistance"
            isChecked = true
            setTextColor(Color.WHITE)
        }
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val p = dp(18)
            setPadding(p, dp(8), p, dp(8))
            addView(input)
            addView(chkEcg)
            addView(chkPicoRaw)
        }
        AlertDialog.Builder(this)
            .setTitle("Start Recording")
            .setView(layout)
            .setPositiveButton("● Start") { _, _ ->
                svc.startOrResumeRecording(
                    customName = input.text.toString().trim(),
                    enableEcg = chkEcg.isChecked,
                    enablePicoRaw = chkPicoRaw.isChecked
                )
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showStopSaveDialog() {
        val svc = service ?: return
        val input = EditText(this).apply {
            hint = "Ride name (e.g. Morning Bike Ride)"
            setText(svc.uiState.value.sessionName)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
        }
        val includeEcg = CheckBox(this).apply {
            text = "Include Polar H10 ECG CSV (${svc.uiState.value.ecgSampleCount} samples)"
            isChecked = svc.uiState.value.ecgSampleCount > 0
            isEnabled = svc.uiState.value.ecgSampleCount > 0
            setTextColor(Color.WHITE)
        }
        val includePicoRaw = CheckBox(this).apply {
            text = "Save Pico Plus 50 Hz Raw CSV locally (${svc.uiState.value.picoRawSampleCount} samples)"
            isChecked = svc.uiState.value.picoRawSampleCount > 0
            isEnabled = svc.uiState.value.picoRawSampleCount > 0
            setTextColor(Color.WHITE)
        }
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val p = dp(18)
            setPadding(p, dp(8), p, dp(8))
            addView(input)
            addView(includeEcg)
            addView(includePicoRaw)
        }
        AlertDialog.Builder(this)
            .setTitle("Stop & Save to Cloudflare")
            .setView(layout)
            .setPositiveButton("Save & Upload") { _, _ ->
                svc.saveAndStop(input.text.toString().trim(), includeEcg.isChecked, includePicoRaw.isChecked) { msg ->
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    @SuppressLint("MissingPermission")
    private fun showPairedSppPicker(slot: SlotId) {
        val adapter = getBluetoothAdapter() ?: return
        val bonded = adapter.bondedDevices.orEmpty().sortedByDescending {
            it.name?.contains("R6", ignoreCase = true) == true
        }
        if (bonded.isEmpty()) {
            Toast.makeText(this, "Pair the R6 Pro in Android Bluetooth settings first.", Toast.LENGTH_LONG).show()
            return
        }
        val labels = bonded.map { "${it.name ?: "Device"} (${it.address})" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Select Paired R6 Pro (SPP)")
            .setItems(labels) { _, idx ->
                service?.connectDevice(slot, bonded[idx])
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    @SuppressLint("MissingPermission")
    private fun showBlePicker(slot: SlotId) {
        val adapter = getBluetoothAdapter() ?: return
        val scanner = adapter.bluetoothLeScanner ?: run {
            Toast.makeText(this, "Turn on Bluetooth first.", Toast.LENGTH_SHORT).show()
            return
        }

        val found = linkedMapOf<String, BluetoothDevice>()
        val labels = mutableListOf<String>()
        val listAdapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, labels)

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val dev = result.device ?: return
                if (found.containsKey(dev.address)) return
                found[dev.address] = dev
                val name = dev.name ?: result.scanRecord?.deviceName ?: "BLE HR Sensor"
                labels.add("$name (${dev.address})  ${result.rssi} dBm")
                runOnUiThread { listAdapter.notifyDataSetChanged() }
            }
        }

        val targetUuid = if (slot.isBreathSensor) BleSensorClient.NUS_SERVICE else BleSensorClient.HR_SERVICE
        val filter = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(targetUuid))
            .build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        // For Pico Plus Breath sensor, scan without strict filter so custom/unadvertised NUS names still appear
        if (slot.isBreathSensor) {
            scanner.startScan(null, settings, callback)
        } else {
            scanner.startScan(listOf(filter), settings, callback)
        }
        val stopHandler = Handler(Looper.getMainLooper())
        val stopScan = {
            try { scanner.stopScan(callback) } catch (_: Exception) {}
        }
        stopHandler.postDelayed(stopScan, 12000L)

        val scanTitle = if (slot.isBreathSensor) "Scanning Pico Plus Breath (BLE NUS)…" else "Scanning BLE Heart Rate (0x180D)…"
        AlertDialog.Builder(this)
            .setTitle(scanTitle)
            .setAdapter(listAdapter) { _, idx ->
                stopScan()
                val dev = found.values.elementAtOrNull(idx)
                if (dev != null) service?.connectDevice(slot, dev)
            }
            .setOnDismissListener { stopScan() }
            .setNegativeButton("Cancel") { _, _ -> stopScan() }
            .show()
    }

    private fun getBluetoothAdapter(): BluetoothAdapter? {
        val mgr = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        return mgr.adapter
    }

    private fun ensurePermissions() {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.BLUETOOTH_CONNECT)
            }
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.BLUETOOTH_SCAN)
            }
        } else {
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (needed.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, needed.toTypedArray(), 42)
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
