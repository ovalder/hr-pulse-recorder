package dev.hrpulselab.recorder

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import kotlinx.coroutines.*
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

/**
 * Native Classic Bluetooth SPP (RFCOMM 0x1101) driver for Otozabu R6 Pro Earbuds.
 * Uses the verified AB-Mate protocol captured directly from the user's R6 Pro:
 *   Unlock / MTU:   00 27 01 00 04 FF 02 02 34
 *   Battery query:  01 27 01 00 02 01 00  -> TLV [0x01, 0x03, L, R, Case]
 *   Start live HR:  02 63 01 00 01 01     -> emits CID 0x62 notify with BPM at payload[7]
 *   Poll trigger:   seq 91 01 00 01 01
 */
@SuppressLint("MissingPermission")
class R6ProSppClient(
    private val slot: SlotId,
    private val onHeartRate: (SlotId, Int, List<Double>, Long) -> Unit,
    private val onState: (SlotId, String, Boolean, Int?, Boolean, Boolean) -> Unit
) {
    companion object {
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805f9b34fb")
    }

    private var scope: CoroutineScope? = null
    private var socket: BluetoothSocket? = null
    private var output: OutputStream? = null
    private var input: InputStream? = null
    private var seq = 0
    private var batteryPct: Int? = null
    @Volatile private var manualDisconnect = false

    fun connect(device: BluetoothDevice) {
        disconnect()
        manualDisconnect = false
        val newScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        scope = newScope

        newScope.launch {
            var attempt = 0
            while (isActive && !manualDisconnect) {
                attempt++
                onState(slot, if (attempt == 1) "Connecting SPP…" else "Reconnecting SPP (#$attempt)…", false, batteryPct, false, false)
                try {
                    val s = device.createRfcommSocketToServiceRecord(SPP_UUID)
                    socket = s
                    s.connect()
                    output = s.outputStream
                    input = s.inputStream
                    seq = 0
                    attempt = 0

                    onState(slot, "Unlocking R6 Pro…", true, batteryPct, false, false)

                    // Start poll coroutine
                    val pollJob = launch {
                        delay(150)
                        sendFrame(0x27, 0x01, byteArrayOf(0xFF.toByte(), 0x02, 0x02, 0x34))
                        delay(300)
                        sendFrame(0x27, 0x01, byteArrayOf(0x01, 0x00))
                        delay(250)
                        sendFrame(0x63, 0x01, byteArrayOf(0x01))
                        delay(150)
                        sendFrame(0x91.toByte(), 0x01, byteArrayOf(0x01))
                        onState(slot, "Connected (SPP)", true, batteryPct, false, false)

                        while (isActive && !manualDisconnect) {
                            delay(2500)
                            try {
                                sendFrame(0x91.toByte(), 0x01, byteArrayOf(0x01))
                            } catch (_: Exception) {
                                break
                            }
                        }
                    }

                    // Blocking frame reader loop
                    readFramesLoop()
                    pollJob.cancel()
                } catch (_: Exception) {
                    // Retry after short delay unless disconnected by user
                } finally {
                    closeSocketOnly()
                }

                if (!manualDisconnect && isActive) {
                    onState(slot, "SPP link lost — retrying…", false, batteryPct, false, false)
                    delay(minOf(12000L, 2500L * maxOf(1, attempt)))
                }
            }
        }
    }

    private fun sendFrame(cid: Byte, type: Byte, payload: ByteArray) {
        val out = output ?: return
        val frame = ByteArray(5 + payload.size)
        frame[0] = (seq and 0x0F).toByte()
        seq++
        frame[1] = cid
        frame[2] = type
        frame[3] = 0x00
        frame[4] = payload.size.toByte()
        System.arraycopy(payload, 0, frame, 5, payload.size)
        synchronized(out) {
            out.write(frame)
            out.flush()
        }
    }

    private fun readFramesLoop() {
        val inp = input ?: return
        val tmp = ByteArray(512)
        val rx = ArrayList<Int>(512)

        while (!manualDisconnect) {
            val count = inp.read(tmp)
            if (count <= 0) break
            for (i in 0 until count) {
                rx.add(tmp[i].toInt() and 0xFF)
            }

            while (rx.size >= 5) {
                val bSeq = rx[0]
                val cid = rx[1]
                val type = rx[2]
                val reserved = rx[3]
                val len = rx[4]

                if (bSeq > 0x0F || (type != 0x01 && type != 0x02 && type != 0x03) || reserved != 0x00 || len > 240) {
                    rx.removeAt(0)
                    continue
                }
                if (rx.size < 5 + len) break

                val payload = IntArray(len) { rx[5 + it] }
                repeat(5 + len) { rx.removeAt(0) }

                if (cid == 0x62 && type == 0x03 && payload.size >= 8) {
                    val bpm = payload[7]
                    if (bpm in 30..240) {
                        onHeartRate(slot, bpm, emptyList(), System.currentTimeMillis())
                    }
                } else if (cid == 0x27 && type == 0x02 && payload.size >= 5 && payload[0] == 0x01 && payload[1] == 0x03) {
                    val left = payload[2]
                    val right = payload[3]
                    batteryPct = minOf(if (left <= 100) left else 100, if (right <= 100) right else 100)
                    onState(slot, "Connected (SPP)", true, batteryPct, false, false)
                }
            }
        }
    }

    private fun closeSocketOnly() {
        try { input?.close() } catch (_: Exception) {}
        try { output?.close() } catch (_: Exception) {}
        try { socket?.close() } catch (_: Exception) {}
        input = null
        output = null
        socket = null
    }

    fun disconnect() {
        manualDisconnect = true
        try {
            if (output != null) sendFrame(0x63, 0x01, byteArrayOf(0x00))
        } catch (_: Exception) {}
        scope?.cancel()
        scope = null
        closeSocketOnly()
        onState(slot, "Disconnected", false, null, false, false)
    }
}
