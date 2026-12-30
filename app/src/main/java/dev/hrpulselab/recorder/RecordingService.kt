package dev.hrpulselab.recorder

import android.app.*
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.ConcurrentHashMap

class RecordingService : Service() {
    companion object {
        private const val CHANNEL_ID = "hr_pulse_recording_channel"
        private const val NOTIF_ID = 1001
    }

    inner class LocalBinder : Binder() {
        fun getService(): RecordingService = this@RecordingService
    }

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private var wakeLock: PowerManager.WakeLock? = null
    private var tickerJob: Job? = null

    private val bleClients = mutableMapOf<SlotId, BleSensorClient>()
    private val sppClient = R6ProSppClient(SlotId.OTOZABU, ::handleHeartRate, ::handleSensorState)

    private val lock = Any()
    private var mode: RecordingMode = RecordingMode.READY
    private var sessionName: String = ""
    private var recordEcgEnabled: Boolean = true
    private var recordPicoRawEnabled: Boolean = true
    private var sessionStartElapsedMs: Long? = null
    private var sessionStartWallMs: Long = System.currentTimeMillis()
    private var accumulatedSec: Double = 0.0
    private var activeSegmentStartMs: Long? = null

    private val samplesBySlot = ConcurrentHashMap<SlotId, MutableList<HrSample>>()
    private val breathSamples = mutableListOf<BreathSample>()
    private val picoRawSamples = ArrayList<PicoRawSample>(32768)
    private val ecgSamples = ArrayList<EcgSample>(65536)
    private val markers = mutableListOf<MarkerEvent>()
    private val sensorStates = ConcurrentHashMap<SlotId, SensorUiState>()

    // Live breathing wave + multi-method R-R BRPM estimation & cloud live push
    private val breathEstimator = BreathEstimator()
    private val liveBrpmSeries = ArrayDeque<BreathChartView.BrpmPoint>(120)
    private var lastLiveEstimates = BreathEstimates()
    @Volatile private var livePushInFlight = false

    private val _uiState = MutableStateFlow(RecorderSnapshot())
    val uiState: StateFlow<RecorderSnapshot> = _uiState.asStateFlow()

    override fun onCreate() {
        super.onCreate()
        SlotId.entries.forEach {
            samplesBySlot[it] = mutableListOf()
            sensorStates[it] = SensorUiState(it)
            if (!it.isSpp) {
                bleClients[it] = BleSensorClient(this, it, ::handleHeartRate, ::handleBreath, ::handlePicoRaw, ::handleEcg, ::handleSensorState)
            }
        }
        createNotificationChannel()
        startForeground(NOTIF_ID, buildNotification("Ready — tap sensors to connect"))
        acquireWakeLock()
        startTicker()
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_STICKY
    }

    override fun onDestroy() {
        tickerJob?.cancel()
        bleClients.values.forEach { it.disconnect() }
        sppClient.disconnect()
        releaseWakeLock()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (wakeLock == null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HRPulseRecorder::RideWakeLock")
        }
        if (wakeLock?.isHeld == false) {
            wakeLock?.acquire(6 * 60 * 60 * 1000L) // up to 6 hours
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {}
    }

    private fun startTicker() {
        tickerJob?.cancel()
        tickerJob = serviceScope.launch {
            while (isActive) {
                val nowWall = System.currentTimeMillis()
                lastLiveEstimates = breathEstimator.estimateFromRr(nowWall)
                val picoSt = sensorStates[SlotId.PICO_BREATH]
                val polarSt = sensorStates[SlotId.POLAR]
                if (picoSt?.connected == true || polarSt?.connected == true) {
                    val pt = BreathChartView.BrpmPoint(
                        pico = picoSt?.latestBrpm,
                        rsaPeak = lastLiveEstimates.rsaPeakBrpm,
                        zeroCross = lastLiveEstimates.zeroCrossBrpm,
                        autoCorr = lastLiveEstimates.autoCorrBrpm
                    )
                    synchronized(lock) {
                        if (liveBrpmSeries.size >= 120) liveBrpmSeries.removeFirst()
                        liveBrpmSeries.addLast(pt)
                    }
                    pushLiveSnapshot()
                }
                publishSnapshot()
                if (mode == RecordingMode.RECORDING) {
                    updateNotification(formatNotifText())
                }
                delay(1000)
            }
        }
    }

    fun connectDevice(slot: SlotId, device: BluetoothDevice) {
        val prev = sensorStates[slot] ?: SensorUiState(slot)
        sensorStates[slot] = prev.copy(
            deviceName = try { device.name } catch (_: SecurityException) { null } ?: slot.displayName,
            deviceAddress = device.address,
            status = "Connecting…"
        )
        if (slot.isSpp) {
            sppClient.connect(device)
        } else {
            bleClients[slot]?.connect(device)
        }
        publishSnapshot()
    }

    fun disconnectDevice(slot: SlotId) {
        if (slot.isSpp) {
            sppClient.disconnect()
        } else {
            bleClients[slot]?.disconnect()
        }
    }

    fun togglePolarEcg(enable: Boolean) {
        bleClients[SlotId.POLAR]?.togglePolarEcg(enable)
    }

    fun startOrResumeRecording(
        customName: String? = null,
        enableEcg: Boolean? = null,
        enablePicoRaw: Boolean? = null
    ) {
        var shouldEnablePolarEcg = false
        synchronized(lock) {
            if (mode == RecordingMode.RECORDING) return
            val nowMs = SystemClock.elapsedRealtime()
            if (sessionStartElapsedMs == null) {
                sessionStartElapsedMs = nowMs
                sessionStartWallMs = System.currentTimeMillis()
                accumulatedSec = 0.0
                sessionName = customName?.trim().orEmpty()
                recordEcgEnabled = enableEcg ?: true
                recordPicoRawEnabled = enablePicoRaw ?: true
                shouldEnablePolarEcg = recordEcgEnabled
            }
            activeSegmentStartMs = nowMs
            mode = RecordingMode.RECORDING
        }
        if (shouldEnablePolarEcg && sensorStates[SlotId.POLAR]?.supportsEcg == true && sensorStates[SlotId.POLAR]?.ecgStreaming != true) {
            bleClients[SlotId.POLAR]?.togglePolarEcg(true)
        }
        acquireWakeLock()
        publishSnapshot("Recording live in background (screen off OK)")
        updateNotification(formatNotifText())
    }

    fun pauseRecording() {
        synchronized(lock) {
            if (mode != RecordingMode.RECORDING) return
            val nowMs = SystemClock.elapsedRealtime()
            val segStart = activeSegmentStartMs
            if (segStart != null) {
                accumulatedSec += (nowMs - segStart) / 1000.0
            }
            activeSegmentStartMs = null
            mode = RecordingMode.PAUSED
        }
        publishSnapshot("Paused — tap Resume or Stop & Save")
        updateNotification("Paused · ${formatMmSs(currentElapsedSec())}")
    }

    fun addMarker(label: String) {
        synchronized(lock) {
            markers.add(MarkerEvent(currentElapsedSec(), label))
        }
        publishSnapshot("Marked phase: $label")
    }

    fun resetSession() {
        synchronized(lock) {
            mode = RecordingMode.READY
            sessionStartElapsedMs = null
            activeSegmentStartMs = null
            accumulatedSec = 0.0
            SlotId.entries.forEach { samplesBySlot[it]?.clear() }
            breathSamples.clear()
            picoRawSamples.clear()
            ecgSamples.clear()
            markers.clear()
            liveBrpmSeries.clear()
            breathEstimator.reset()
            lastLiveEstimates = BreathEstimates()
            sessionName = ""
            SlotId.entries.forEach { s ->
                val cur = sensorStates[s] ?: SensorUiState(s)
                sensorStates[s] = cur.copy(packetCount = 0)
            }
        }
        publishSnapshot("Reset — sensors stay connected (READY)")
        updateNotification("Ready — tap Start Recording")
    }

    fun saveAndStop(name: String, includeEcg: Boolean, includePicoRaw: Boolean = true, onDone: (String) -> Unit) {
        pauseRecording()
        val chosenName = name.ifBlank { sessionName }
        val finalName = chosenName.ifBlank {
            "Ride ${SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())}"
        }

        val samplesCopy: Map<SlotId, List<HrSample>>
        val breathCopy: List<BreathSample>
        val picoRawCopy: List<PicoRawSample>
        val markersCopy: List<MarkerEvent>
        val ecgCopy: List<EcgSample>
        val startWall: Long
        val durSec: Double
        val devCount: Int

        synchronized(lock) {
            samplesCopy = SlotId.entries.associateWith { samplesBySlot[it]?.toList().orEmpty() }
            breathCopy = breathSamples.toList()
            picoRawCopy = if (includePicoRaw) picoRawSamples.toList() else emptyList()
            markersCopy = markers.toList()
            ecgCopy = if (includeEcg) ecgSamples.toList() else emptyList()
            startWall = sessionStartWallMs
            durSec = currentElapsedSec()
            devCount = samplesCopy.values.count { it.isNotEmpty() } + if (breathCopy.isNotEmpty()) 1 else 0
        }

        publishSnapshot("Building real-data CSV & uploading to Cloudflare…")

        serviceScope.launch(Dispatchers.IO) {
            val csv = SessionExporter.buildSessionCsv(samplesCopy, breathCopy, markersCopy, startWall)
            val ecgCsv = SessionExporter.buildEcgCsv(ecgCopy)
            val picoRawCsv = SessionExporter.buildPicoRawCsv(picoRawCopy)
            val localFile = SessionExporter.saveLocalBackup(this@RecordingService, finalName, csv, ecgCsv, picoRawCsv)
            val uploadRes = SessionExporter.uploadToCloudflare(finalName, durSec, devCount, csv, ecgCsv)
            val extra = if (picoRawCsv.isNotEmpty()) " (+ ${picoRawCopy.size} Pico 50Hz raw saved locally)" else ""

            val resultMsg = if (uploadRes.isSuccess) {
                val id = uploadRes.getOrNull().orEmpty()
                "✓ Uploaded to Cloudflare ($id) & saved locally: ${localFile.name}$extra"
            } else {
                "⚠ Saved locally (${localFile.name})$extra, cloud upload failed: ${uploadRes.exceptionOrNull()?.message}"
            }

            withContext(Dispatchers.Main) {
                publishSnapshot(resultMsg)
                updateNotification("Saved: $finalName")
                onDone(resultMsg)
            }
        }
    }

    private fun currentElapsedSec(): Double {
        val seg = activeSegmentStartMs
        return if (mode == RecordingMode.RECORDING && seg != null) {
            accumulatedSec + (SystemClock.elapsedRealtime() - seg) / 1000.0
        } else {
            accumulatedSec
        }
    }

    private fun handleHeartRate(slot: SlotId, bpm: Int, rrs: List<Double>, wallMs: Long) {
        synchronized(lock) {
            val cur = sensorStates[slot] ?: SensorUiState(slot)
            val newCount = if (mode == RecordingMode.RECORDING) cur.packetCount + 1 else cur.packetCount
            sensorStates[slot] = cur.copy(
                latestBpm = bpm,
                latestRrMs = rrs.lastOrNull() ?: cur.latestRrMs,
                packetCount = newCount,
                connected = true
            )
            if (mode == RecordingMode.RECORDING) {
                val tSec = currentElapsedSec()
                samplesBySlot[slot]?.add(HrSample(tSec, wallMs, bpm, rrs))
            }
        }
        if (slot == SlotId.POLAR && rrs.isNotEmpty()) {
            breathEstimator.onRrIntervals(rrs, wallMs)
        }
    }

    private fun handleBreath(slot: SlotId, sample: BreathSample) {
        synchronized(lock) {
            val cur = sensorStates[slot] ?: SensorUiState(slot)
            val newCount = if (mode == RecordingMode.RECORDING) cur.packetCount + 1 else cur.packetCount
            sensorStates[slot] = cur.copy(
                latestBrpm = sample.brpm,
                latestInhaleSec = sample.inhaleSec ?: cur.latestInhaleSec,
                latestPauseInSec = sample.pauseInSec ?: cur.latestPauseInSec,
                latestExhaleSec = sample.exhaleSec ?: cur.latestExhaleSec,
                latestPauseOutSec = sample.pauseOutSec ?: cur.latestPauseOutSec,
                latestRawStretch = sample.rawStretch ?: cur.latestRawStretch,
                packetCount = newCount,
                connected = true
            )
            if (mode == RecordingMode.RECORDING) {
                breathSamples.add(sample.copy(tSec = currentElapsedSec()))
            }
        }
    }

    private fun handlePicoRaw(slot: SlotId, batchValues: DoubleArray, wallMs: Long) {
        breathEstimator.onPicoRaw(batchValues, wallMs)
        synchronized(lock) {
            val cur = sensorStates[slot] ?: SensorUiState(slot)
            sensorStates[slot] = cur.copy(
                latestRawStretch = batchValues.lastOrNull() ?: cur.latestRawStretch,
                connected = true
            )
            if (mode != RecordingMode.RECORDING || !recordPicoRawEnabled) return
            if (picoRawSamples.size > 1_000_000) return // ~5.5h cap at 50 Hz
            val nowSec = currentElapsedSec()
            val dtSec = 1.0 / 50.0
            for (i in batchValues.indices) {
                val offsetSec = (batchValues.size - 1 - i) * dtSec
                val t = maxOf(0.0, nowSec - offsetSec)
                val w = wallMs - (offsetSec * 1000.0).toLong()
                picoRawSamples.add(PicoRawSample(t, w, batchValues[i]))
            }
        }
    }

    private fun handleEcg(slot: SlotId, batchUv: IntArray, wallMs: Long) {
        // Always feed live EDR beat-feature extractor (even in READY mode)
        breathEstimator.onEcgBatch(batchUv, wallMs)
        if (mode != RecordingMode.RECORDING || !recordEcgEnabled) return
        val nowSec = currentElapsedSec()
        val dtSec = 1.0 / 130.0
        synchronized(lock) {
            if (ecgSamples.size > 1_500_000) return // ~3h cap
            for (i in batchUv.indices) {
                val offsetSec = (batchUv.size - 1 - i) * dtSec
                val t = maxOf(0.0, nowSec - offsetSec)
                val w = wallMs - (offsetSec * 1000.0).toLong()
                ecgSamples.add(EcgSample(t, w, batchUv[i]))
            }
        }
    }

    private fun handleSensorState(
        slot: SlotId,
        status: String,
        connected: Boolean,
        batteryPct: Int?,
        supportsEcg: Boolean,
        ecgStreaming: Boolean
    ) {
        val cur = sensorStates[slot] ?: SensorUiState(slot)
        sensorStates[slot] = cur.copy(
            status = status,
            connected = connected,
            batteryPct = batteryPct ?: cur.batteryPct,
            supportsEcg = supportsEcg,
            ecgStreaming = ecgStreaming
        )
        publishSnapshot()
    }

    private fun publishSnapshot(message: String? = null) {
        val msg = message ?: _uiState.value.statusMessage
        val seriesCopy = synchronized(lock) { liveBrpmSeries.toList() }
        _uiState.value = RecorderSnapshot(
            mode = mode,
            elapsedSec = currentElapsedSec(),
            sessionName = sessionName,
            recordEcgEnabled = recordEcgEnabled,
            recordPicoRawEnabled = recordPicoRawEnabled,
            ecgSampleCount = synchronized(lock) { ecgSamples.size },
            picoRawSampleCount = synchronized(lock) { picoRawSamples.size },
            relativeWave = breathEstimator.getRelativeWave(),
            brpmSeries = seriesCopy,
            rsaPeakBrpm = lastLiveEstimates.rsaPeakBrpm,
            zeroCrossBrpm = lastLiveEstimates.zeroCrossBrpm,
            autoCorrBrpm = lastLiveEstimates.autoCorrBrpm,
            sensors = SlotId.entries.associateWith { sensorStates[it] ?: SensorUiState(it) },
            statusMessage = msg
        )
    }

    private fun pushLiveSnapshot() {
        if (livePushInFlight) return
        livePushInFlight = true
        val wave = breathEstimator.getRelativeWave()
        val seriesCopy = synchronized(lock) { liveBrpmSeries.toList() }
        val pico = sensorStates[SlotId.PICO_BREATH]
        val polar = sensorStates[SlotId.POLAR]
        val est = lastLiveEstimates
        val curMode = mode.name
        val elSec = currentElapsedSec()
        val ecgCount = synchronized(lock) { ecgSamples.size }

        serviceScope.launch(Dispatchers.IO) {
            try {
                val root = org.json.JSONObject().apply {
                    put("mode", curMode)
                    put("elapsedSec", Math.round(elSec * 10.0) / 10.0)
                    put("wave", org.json.JSONArray(wave.map { Math.round(it * 10.0) / 10.0 }))
                    put("breath", org.json.JSONObject().apply {
                        put("connected", pico?.connected == true)
                        put("brpm", pico?.latestBrpm ?: org.json.JSONObject.NULL)
                        put("in_s", pico?.latestInhaleSec ?: org.json.JSONObject.NULL)
                        put("p_in", pico?.latestPauseInSec ?: org.json.JSONObject.NULL)
                        put("ex_s", pico?.latestExhaleSec ?: org.json.JSONObject.NULL)
                        put("p_out", pico?.latestPauseOutSec ?: org.json.JSONObject.NULL)
                    })
                    put("polar", org.json.JSONObject().apply {
                        put("connected", polar?.connected == true)
                        put("bpm", polar?.latestBpm ?: org.json.JSONObject.NULL)
                        put("rr_ms", polar?.latestRrMs ?: org.json.JSONObject.NULL)
                        put("ecgStreaming", polar?.ecgStreaming == true)
                        put("ecgCount", ecgCount)
                        put("rsaPeakBrpm", est.rsaPeakBrpm?.let { Math.round(it * 10.0) / 10.0 } ?: org.json.JSONObject.NULL)
                        put("zeroCrossBrpm", est.zeroCrossBrpm?.let { Math.round(it * 10.0) / 10.0 } ?: org.json.JSONObject.NULL)
                        put("autoCorrBrpm", est.autoCorrBrpm?.let { Math.round(it * 10.0) / 10.0 } ?: org.json.JSONObject.NULL)
                        val rrArr = org.json.JSONArray()
                        for ((ts, rr) in breathEstimator.getRrHistory()) {
                            rrArr.put(org.json.JSONArray().apply {
                                put(ts)
                                put(Math.round(rr * 10.0) / 10.0)
                            })
                        }
                        put("rrHistory", rrArr)
                        val edrArr = org.json.JSONArray()
                        for ((ts, qrsAmp, rsSlope) in breathEstimator.getEdrHistory()) {
                            edrArr.put(org.json.JSONArray().apply {
                                put(ts)
                                put(Math.round(qrsAmp))
                                put(Math.round(rsSlope * 10.0) / 10.0)
                            })
                        }
                        put("edrHistory", edrArr)
                    })
                    val arr = org.json.JSONArray()
                    val startIdx = maxOf(0, seriesCopy.size - 90)
                    for (i in startIdx until seriesCopy.size) {
                        val pt = seriesCopy[i]
                        arr.put(org.json.JSONObject().apply {
                            put("p", pt.pico ?: org.json.JSONObject.NULL)
                            put("r", pt.rsaPeak?.let { Math.round(it * 10.0) / 10.0 } ?: org.json.JSONObject.NULL)
                            put("z", pt.zeroCross?.let { Math.round(it * 10.0) / 10.0 } ?: org.json.JSONObject.NULL)
                            put("a", pt.autoCorr?.let { Math.round(it * 10.0) / 10.0 } ?: org.json.JSONObject.NULL)
                        })
                    }
                    put("series", arr)
                }
                val conn = (java.net.URL("https://hr-pulse-lab.pages.dev/api/live").openConnection() as java.net.HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 2500
                    readTimeout = 2500
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
                conn.outputStream.use { it.write(root.toString().toByteArray(Charsets.UTF_8)) }
                conn.responseCode
                conn.disconnect()
            } catch (_: Exception) {
                // Silent if offline — never interrupt BLE recording
            } finally {
                livePushInFlight = false
            }
        }
    }

    private fun formatNotifText(): String {
        val parts = SlotId.entries.mapNotNull { slot ->
            val st = sensorStates[slot]
            if (st?.latestBpm != null && st.connected) "${slot.key.replaceFirstChar { it.uppercase() }} ${st.latestBpm}" else null
        }
        val t = formatMmSs(currentElapsedSec())
        return if (parts.isEmpty()) "Recording $t" else "$t · ${parts.joinToString(" | ")}"
    }

    private fun formatMmSs(sec: Double): String {
        val s = maxOf(0, sec.toInt())
        val h = s / 3600
        val m = (s % 3600) / 60
        val rem = s % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, rem)
        else String.format(Locale.US, "%02d:%02d", m, rem)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "HR Pulse Background Recording",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps Polar H10, R6 Pro, Pixel Watch 4, and Garmin streaming with screen off"
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
            .setContentTitle("HR Pulse Recorder")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotification(text))
    }
}
