package dev.hrpulselab.recorder

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.*
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Generates REAL-DATA-ONLY CSV files matching HR Pulse Lab (https://hr-pulse-lab.pages.dev)
 * column-for-column (ZERO interpolation, ZERO held points), saves local backup, and uploads
 * straight to Cloudflare KV (/api/sessions).
 */
object SessionExporter {
    private const val CLOUD_API_URL = "https://hr-pulse-lab.pages.dev/api/sessions"
    private const val MAX_HR = 190.0

    private fun iso(wallMs: Long): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("UTC")
        return sdf.format(Date(wallMs))
    }

    private fun zone(bpm: Int): Int {
        val pct = bpm / MAX_HR
        return when {
            pct < 0.5 -> 0
            pct < 0.6 -> 1
            pct < 0.7 -> 2
            pct < 0.8 -> 3
            pct < 0.9 -> 4
            else -> 5
        }
    }

    fun buildSessionCsv(
        samplesBySlot: Map<SlotId, List<HrSample>>,
        breathSamples: List<BreathSample>,
        markers: List<MarkerEvent>,
        startWallMs: Long
    ): String {
        val hrSlots = SlotId.entries.filter { !it.isBreathSensor }
        val refSlot = SlotId.POLAR

        val bpmBySec = mutableMapOf<SlotId, MutableMap<Int, Pair<Int, Double>>>()
        val rrBySec = mutableMapOf<SlotId, MutableMap<Int, MutableList<Double>>>()
        val breathBySec = mutableMapOf<Int, Pair<BreathSample, Double>>()
        var maxSec = 0

        for (slot in hrSlots) {
            val bMap = mutableMapOf<Int, Pair<Int, Double>>()
            val rMap = mutableMapOf<Int, MutableList<Double>>()
            for (s in samplesBySlot[slot].orEmpty()) {
                val k = s.tSec.roundToInt()
                maxSec = max(maxSec, k)
                val dist = abs(s.tSec - k)
                val prev = bMap[k]
                if (prev == null || dist < prev.second) {
                    bMap[k] = Pair(s.bpm, dist)
                }
                if (s.rrIntervalsMs.isNotEmpty()) {
                    rMap.getOrPut(k) { mutableListOf() }.addAll(s.rrIntervalsMs)
                }
            }
            bpmBySec[slot] = bMap
            rrBySec[slot] = rMap
        }

        for (b in breathSamples) {
            val k = b.tSec.roundToInt()
            maxSec = max(maxSec, k)
            val dist = abs(b.tSec - k)
            val prev = breathBySec[k]
            if (prev == null || dist < prev.second) {
                breathBySec[k] = Pair(b, dist)
            }
        }

        val markerMap = markers.associate { it.tSec.roundToInt() to it.label }
        val headers = mutableListOf("elapsed_sec", "iso_timestamp", "event_marker")
        for (s in hrSlots) {
            headers.add("${s.key}_bpm")
            headers.add("${s.key}_zone")
            headers.add("${s.key}_rr_ms")
        }
        if (breathSamples.isNotEmpty()) {
            headers.add("pico_breath_brpm")
            headers.add("pico_inhale_s")
            headers.add("pico_pause_in_s")
            headers.add("pico_exhale_s")
            headers.add("pico_pause_out_s")
            headers.add("pico_breath_raw")
        }
        for (s in hrSlots) {
            if (s == refSlot) continue
            headers.add("${s.key}_minus_${refSlot.key}_bpm")
            headers.add("${s.key}_abs_error_bpm")
            headers.add("${s.key}_running_mae_bpm")
            headers.add("${s.key}_running_bias_bpm")
            headers.add("${s.key}_zone_match")
        }

        val sb = StringBuilder()
        sb.appendLine(headers.joinToString(","))

        val runCount = mutableMapOf<SlotId, Int>()
        val runAbs = mutableMapOf<SlotId, Double>()
        val runDiff = mutableMapOf<SlotId, Double>()

        for (sec in 0..maxSec) {
            val hasMarker = markerMap.containsKey(sec)
            val hasAnyReal = hrSlots.any { bpmBySec[it]?.containsKey(sec) == true } || breathBySec.containsKey(sec)
            if (!hasAnyReal && !hasMarker) continue

            val row = mutableListOf<String>()
            row.add(sec.toString())
            row.add(iso(startWallMs + sec * 1000L))
            val mk = markerMap[sec]
            row.add(if (mk != null) "\"${mk.replace("\"", "\"\"")}\"" else "")

            for (s in hrSlots) {
                val bpm = bpmBySec[s]?.get(sec)?.first
                row.add(bpm?.let { "$it.0" } ?: "")
                row.add(bpm?.let { zone(it).toString() } ?: "")
                val rrs = rrBySec[s]?.get(sec)
                row.add(if (!rrs.isNullOrEmpty()) String.format(Locale.US, "%.1f", rrs.average()) else "")
            }

            if (breathSamples.isNotEmpty()) {
                val b = breathBySec[sec]?.first
                row.add(b?.let { String.format(Locale.US, "%.1f", it.brpm) } ?: "")
                row.add(b?.inhaleSec?.let { String.format(Locale.US, "%.2f", it) } ?: "")
                row.add(b?.pauseInSec?.let { String.format(Locale.US, "%.2f", it) } ?: "")
                row.add(b?.exhaleSec?.let { String.format(Locale.US, "%.2f", it) } ?: "")
                row.add(b?.pauseOutSec?.let { String.format(Locale.US, "%.2f", it) } ?: "")
                row.add(b?.rawStretch?.let { String.format(Locale.US, "%.1f", it) } ?: "")
            }

            val refBpm = bpmBySec[refSlot]?.get(sec)?.first
            val refZone = refBpm?.let { zone(it) }
            for (s in hrSlots) {
                if (s == refSlot) continue
                val bpm = bpmBySec[s]?.get(sec)?.first
                if (bpm != null && refBpm != null && refZone != null) {
                    val diff = (bpm - refBpm).toDouble()
                    val absErr = abs(diff)
                    val c = (runCount[s] ?: 0) + 1
                    val a = (runAbs[s] ?: 0.0) + absErr
                    val d = (runDiff[s] ?: 0.0) + diff
                    runCount[s] = c
                    runAbs[s] = a
                    runDiff[s] = d
                    row.add(String.format(Locale.US, "%.2f", diff))
                    row.add(String.format(Locale.US, "%.2f", absErr))
                    row.add(String.format(Locale.US, "%.2f", a / c))
                    row.add(String.format(Locale.US, "%.2f", d / c))
                    row.add(if (zone(bpm) == refZone) "1" else "0")
                } else {
                    row.addAll(listOf("", "", "", "", ""))
                }
            }
            sb.appendLine(row.joinToString(","))
        }
        return sb.toString()
    }

    fun buildEcgCsv(ecgSamples: List<EcgSample>): String {
        if (ecgSamples.isEmpty()) return ""
        val sb = StringBuilder(ecgSamples.size * 42)
        sb.appendLine("sample_index,elapsed_sec,iso_timestamp,ecg_uv")
        ecgSamples.forEachIndexed { idx, pt ->
            sb.append(idx).append(',')
                .append(String.format(Locale.US, "%.4f", pt.tSec)).append(',')
                .append(iso(pt.wallMs)).append(',')
                .append(pt.uv).append('\n')
        }
        return sb.toString()
    }

    fun buildPicoRawCsv(rawSamples: List<PicoRawSample>): String {
        if (rawSamples.isEmpty()) return ""
        val sb = StringBuilder(rawSamples.size * 44)
        sb.appendLine("sample_index,elapsed_sec,iso_timestamp,resistance_value")
        rawSamples.forEachIndexed { idx, pt ->
            sb.append(idx).append(',')
                .append(String.format(Locale.US, "%.4f", pt.tSec)).append(',')
                .append(iso(pt.wallMs)).append(',')
                .append(String.format(Locale.US, "%.3f", pt.value)).append('\n')
        }
        return sb.toString()
    }

    fun saveLocalBackup(context: Context, name: String, csv: String, ecgCsv: String, picoRawCsv: String = ""): File {
        val safe = name.replace(Regex("[^a-zA-Z0-9_-]"), "_")
        val dir = context.getExternalFilesDir(null) ?: context.filesDir
        val out = File(dir, "$safe.csv")
        out.writeText(csv)
        if (ecgCsv.isNotEmpty()) {
            File(dir, "${safe}_ecg.csv").writeText(ecgCsv)
        }
        if (picoRawCsv.isNotEmpty()) {
            File(dir, "${safe}_pico_raw.csv").writeText(picoRawCsv)
        }
        return out
    }

    fun uploadToCloudflare(
        name: String,
        durationSec: Double,
        deviceCount: Int,
        csv: String,
        ecgCsv: String
    ): Result<String> {
        return try {
            val conn = (URL(CLOUD_API_URL).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 15000
                readTimeout = 30000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }

            val payload = JSONObject().apply {
                put("name", name)
                put("durationSec", durationSec)
                put("deviceCount", deviceCount)
                put("csv", csv)
                if (ecgCsv.isNotEmpty() && ecgCsv.length < 23 * 1024 * 1024) {
                    put("ecgCsv", ecgCsv)
                }
            }.toString()

            conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.readText().orEmpty()
            conn.disconnect()

            if (code in 200..299) {
                val id = JSONObject(body).optJSONObject("session")?.optString("id").orEmpty()
                Result.success(id)
            } else {
                Result.failure(Exception("HTTP $code: $body"))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}
