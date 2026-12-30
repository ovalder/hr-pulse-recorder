package dev.hrpulselab.recorder

enum class SlotId(
    val key: String,
    val displayName: String,
    val colorHex: String,
    val isSpp: Boolean = false,
    val isBreathSensor: Boolean = false
) {
    POLAR("polar", "Polar H10", "#38BDF8"),
    OTOZABU("otozabu", "Otozabu R6 Pro", "#FB923C", isSpp = true),
    PIXEL("pixel", "Pixel Watch 4", "#E879F9"),
    GARMIN("garmin", "Garmin Venu 2", "#34D399"),
    PICO_BREATH("pico_breath", "Pico Plus Breath", "#FACC15", isBreathSensor = true)
}

data class HrSample(
    val tSec: Double,
    val wallMs: Long,
    val bpm: Int,
    val rrIntervalsMs: List<Double> = emptyList()
)

data class BreathSample(
    val tSec: Double,
    val wallMs: Long,
    val brpm: Double,
    val inhaleSec: Double? = null,
    val pauseInSec: Double? = null,
    val exhaleSec: Double? = null,
    val pauseOutSec: Double? = null,
    val rawStretch: Double? = null
)

data class PicoRawSample(
    val tSec: Double,
    val wallMs: Long,
    val value: Double
)

data class EcgSample(
    val tSec: Double,
    val wallMs: Long,
    val uv: Int
)

data class MarkerEvent(
    val tSec: Double,
    val label: String
)

data class SensorUiState(
    val slot: SlotId,
    val status: String = "Disconnected",
    val connected: Boolean = false,
    val deviceName: String? = null,
    val deviceAddress: String? = null,
    val latestBpm: Int? = null,
    val latestBrpm: Double? = null,
    val latestInhaleSec: Double? = null,
    val latestPauseInSec: Double? = null,
    val latestExhaleSec: Double? = null,
    val latestPauseOutSec: Double? = null,
    val latestRawStretch: Double? = null,
    val latestRrMs: Double? = null,
    val batteryPct: Int? = null,
    val packetCount: Int = 0,
    val supportsEcg: Boolean = false,
    val ecgStreaming: Boolean = false
)

enum class RecordingMode {
    READY,
    RECORDING,
    PAUSED
}

data class RecorderSnapshot(
    val mode: RecordingMode = RecordingMode.READY,
    val elapsedSec: Double = 0.0,
    val sessionName: String = "",
    val recordEcgEnabled: Boolean = true,
    val recordPicoRawEnabled: Boolean = true,
    val ecgSampleCount: Int = 0,
    val picoRawSampleCount: Int = 0,
    val relativeWave: List<Double> = emptyList(),
    val brpmSeries: List<BreathChartView.BrpmPoint> = emptyList(),
    val rsaPeakBrpm: Double? = null,
    val zeroCrossBrpm: Double? = null,
    val autoCorrBrpm: Double? = null,
    val sensors: Map<SlotId, SensorUiState> = SlotId.entries.associateWith { SensorUiState(it) },
    val statusMessage: String = "Connect sensors, then tap Start Recording"
)
