package dev.hrpulselab.recorder

import android.annotation.SuppressLint
import android.bluetooth.*
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.util.UUID

@SuppressLint("MissingPermission")
class BleSensorClient(
    private val context: Context,
    val slot: SlotId,
    private val onHeartRate: (SlotId, Int, List<Double>, Long) -> Unit,
    private val onBreath: (SlotId, BreathSample) -> Unit,
    private val onPicoRaw: (SlotId, DoubleArray, Long) -> Unit,
    private val onEcg: (SlotId, IntArray, Long) -> Unit,
    private val onState: (SlotId, String, Boolean, Int?, Boolean, Boolean) -> Unit
) {
    companion object {
        val HR_SERVICE: UUID = UUID.fromString("0000180d-0000-1000-8000-00805f9b34fb")
        val HR_MEASUREMENT: UUID = UUID.fromString("00002a37-0000-1000-8000-00805f9b34fb")
        val BATTERY_SERVICE: UUID = UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb")
        val BATTERY_LEVEL: UUID = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb")
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        // Polar H10 PMD Raw 130 Hz ECG Service
        val POLAR_PMD_SERVICE: UUID = UUID.fromString("fb005c80-02e7-f387-1cad-8acd2d8df0c8")
        val POLAR_PMD_CONTROL: UUID = UUID.fromString("fb005c81-02e7-f387-1cad-8acd2d8df0c8")
        val POLAR_PMD_DATA: UUID = UUID.fromString("fb005c82-02e7-f387-1cad-8acd2d8df0c8")

        // Nordic UART Service (NUS) for Raspberry Pi Pico Plus Breath Sensor
        // Accepts UTF-8 text lines like "14.5\n" (brpm) or "14.5,24310\n" (brpm,raw_adc)
        val NUS_SERVICE: UUID = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
        val NUS_TX_NOTIFY: UUID = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")
    }

    private var gatt: BluetoothGatt? = null
    private var device: BluetoothDevice? = null
    private var pmdControl: BluetoothGattCharacteristic? = null
    private var pmdData: BluetoothGattCharacteristic? = null
    private var batteryPct: Int? = null
    private var supportsEcg = false
    private var ecgStreaming = false
    private var wantEcg = false
    private var ecgStartStage = 0 // 0=idle, 1=enabling PMD_CONTROL indicate, 2=enabling PMD_DATA notify, 3=sending start cmd
    private var manualDisconnect = false
    private var reconnectAttempt = 0
    private val mainHandler = Handler(Looper.getMainLooper())

    fun connect(btDevice: BluetoothDevice) {
        disconnect()
        manualDisconnect = false
        reconnectAttempt = 0
        device = btDevice
        onState(slot, "Connecting…", false, null, false, false)
        gatt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            btDevice.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        } else {
            btDevice.connectGatt(context, false, gattCallback)
        }
    }

    fun disconnect() {
        manualDisconnect = true
        ecgStreaming = false
        wantEcg = false
        ecgStartStage = 0
        mainHandler.removeCallbacksAndMessages(null)
        try {
            gatt?.disconnect()
            gatt?.close()
        } catch (_: Exception) {}
        gatt = null
        onState(slot, "Disconnected", false, null, false, false)
    }

    fun togglePolarEcg(enable: Boolean) {
        wantEcg = enable
        val g = gatt ?: return
        val ctrl = pmdControl ?: return
        val data = pmdData ?: return

        if (enable) {
            // Polar H10 PMD Control (fb005c81) requires INDICATE, and PMD Data (fb005c82)
            // requires NOTIFY. Chain them strictly via onDescriptorWrite so Android never
            // drops a write while the previous GATT operation is still in flight.
            ecgStartStage = 1
            onState(slot, "Starting ECG…", true, batteryPct, supportsEcg, ecgStreaming)
            enableCccd(g, ctrl, indicate = true)
        } else {
            ecgStartStage = 0
            val stopCmd = byteArrayOf(0x03, 0x00)
            writeChar(g, ctrl, stopCmd)
            ecgStreaming = false
            onState(slot, "Connected", true, batteryPct, supportsEcg, ecgStreaming)
        }
    }

    private fun enableNotify(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
        enableCccd(g, ch, indicate = false)
    }

    private fun enableCccd(g: BluetoothGatt, ch: BluetoothGattCharacteristic, indicate: Boolean) {
        g.setCharacteristicNotification(ch, true)
        val desc = ch.getDescriptor(CCCD) ?: return
        val value = if (indicate) {
            BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
        } else {
            BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeDescriptor(desc, value)
        } else {
            @Suppress("DEPRECATION")
            desc.value = value
            @Suppress("DEPRECATION")
            g.writeDescriptor(desc)
        }
    }

    private fun writeChar(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeCharacteristic(ch, value, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
        } else {
            @Suppress("DEPRECATION")
            ch.value = value
            @Suppress("DEPRECATION")
            g.writeCharacteristic(ch)
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                reconnectAttempt = 0
                onState(slot, "Discovering services…", false, batteryPct, false, false)
                mainHandler.postDelayed({ g.discoverServices() }, 350)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                ecgStreaming = false
                ecgStartStage = 0
                if (manualDisconnect) {
                    onState(slot, "Disconnected", false, null, false, false)
                    return
                }
                scheduleReconnect()
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                onState(slot, "Service discovery failed", false, null, false, false)
                return
            }

            if (slot.isBreathSensor) {
                val nusChar = g.getService(NUS_SERVICE)?.getCharacteristic(NUS_TX_NOTIFY)
                if (nusChar != null) {
                    enableNotify(g, nusChar)
                    onState(slot, "Connected (NUS)", true, batteryPct, false, false)
                    return
                }
                // Fallback: allow any notify characteristic under NUS or custom Pico service if present
                onState(slot, "No NUS 6E400001 service", false, null, false, false)
                return
            }

            val hrSvc = g.getService(HR_SERVICE)
            val hrChar = hrSvc?.getCharacteristic(HR_MEASUREMENT)
            if (hrChar == null) {
                onState(slot, "No 0x180D HR service", false, null, false, false)
                return
            }

            // Check Polar H10 PMD ECG support
            val pmdSvc = g.getService(POLAR_PMD_SERVICE)
            pmdControl = pmdSvc?.getCharacteristic(POLAR_PMD_CONTROL)
            pmdData = pmdSvc?.getCharacteristic(POLAR_PMD_DATA)
            supportsEcg = (pmdControl != null && pmdData != null)

            enableNotify(g, hrChar)
            onState(slot, "Connected", true, batteryPct, supportsEcg, ecgStreaming)

            // Read battery after CCCD write settles
            mainHandler.postDelayed({
                val battChar = g.getService(BATTERY_SERVICE)?.getCharacteristic(BATTERY_LEVEL)
                if (battChar != null) {
                    g.readCharacteristic(battChar)
                }
                if (wantEcg && supportsEcg) {
                    togglePolarEcg(true)
                }
            }, 600)
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicRead(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS && ch.uuid == BATTERY_LEVEL) {
                @Suppress("DEPRECATION")
                val v = ch.value
                if (v != null && v.isNotEmpty()) {
                    batteryPct = v[0].toInt() and 0xFF
                    onState(slot, if (ecgStreaming) "Streaming HR + ECG" else "Connected", true, batteryPct, supportsEcg, ecgStreaming)
                }
            }
        }

        override fun onCharacteristicRead(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS && ch.uuid == BATTERY_LEVEL && value.isNotEmpty()) {
                batteryPct = value[0].toInt() and 0xFF
                onState(slot, if (ecgStreaming) "Streaming HR + ECG" else "Connected", true, batteryPct, supportsEcg, ecgStreaming)
            }
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            val data = ch.value ?: return
            handleBytes(ch.uuid, data)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            val chUuid = descriptor.characteristic?.uuid ?: return
            if (chUuid == POLAR_PMD_CONTROL && ecgStartStage == 1) {
                val data = pmdData
                if (status == BluetoothGatt.GATT_SUCCESS && data != null) {
                    ecgStartStage = 2
                    enableCccd(g, data, indicate = false)
                } else {
                    ecgStartStage = 0
                    onState(slot, "ECG ctrl failed ($status)", true, batteryPct, supportsEcg, false)
                }
            } else if (chUuid == POLAR_PMD_DATA && ecgStartStage == 2) {
                val ctrl = pmdControl
                if (status == BluetoothGatt.GATT_SUCCESS && ctrl != null) {
                    ecgStartStage = 3
                    val startCmd = byteArrayOf(
                        0x02, 0x00, 0x00, 0x01, 0x82.toByte(), 0x00,
                        0x01, 0x01, 0x0E, 0x00
                    )
                    writeChar(g, ctrl, startCmd)
                    ecgStreaming = true
                    onState(slot, "Streaming HR + ECG", true, batteryPct, supportsEcg, ecgStreaming)
                } else {
                    ecgStartStage = 0
                    onState(slot, "ECG data failed ($status)", true, batteryPct, supportsEcg, false)
                }
            }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray) {
            handleBytes(ch.uuid, value)
        }
    }

    private fun handleBytes(uuid: UUID, data: ByteArray) {
        val nowWall = System.currentTimeMillis()
        if (uuid == HR_MEASUREMENT && data.size >= 2) {
            val flags = data[0].toInt() and 0xFF
            val is16Bit = (flags and 0x01) != 0
            val hasEnergy = (flags and 0x08) != 0
            val hasRr = (flags and 0x10) != 0

            var offset = 1
            val bpm = if (is16Bit && data.size >= 3) {
                val v = (data[1].toInt() and 0xFF) or ((data[2].toInt() and 0xFF) shl 8)
                offset += 2
                v
            } else {
                val v = data[1].toInt() and 0xFF
                offset += 1
                v
            }

            if (hasEnergy && data.size >= offset + 2) offset += 2

            val rrs = mutableListOf<Double>()
            if (hasRr) {
                while (offset + 1 < data.size) {
                    val raw = (data[offset].toInt() and 0xFF) or ((data[offset + 1].toInt() and 0xFF) shl 8)
                    val rrMs = (raw / 1024.0) * 1000.0
                    if (rrMs in 200.0..2500.0) {
                        rrs.add(Math.round(rrMs * 10.0) / 10.0)
                    }
                    offset += 2
                }
            }

            if (bpm in 25..255) {
                onHeartRate(slot, bpm, rrs, nowWall)
            }
        } else if (uuid == NUS_TX_NOTIFY && data.isNotEmpty()) {
            // Parse Pico Plus rubber-cord breath stream (UTF-8 lines):
            //   50 Hz raw resistance batch: R,v1,v2,v3,...\n  (ohms / ADC / volts)
            //   Full breath cycle:          brpm,inhale_s,pause_in_s,exhale_s,pause_out_s[,raw_adc]\n
            //   Simple breath rate:         brpm[,raw_adc]\n
            val text = String(data, Charsets.UTF_8).trim()
            for (line in text.split('\n', '\r')) {
                val trimmed = line.trim()
                if (trimmed.isEmpty()) continue
                if (trimmed.startsWith("R,", ignoreCase = true)) {
                    val vals = trimmed.substring(2)
                        .split(',')
                        .mapNotNull { it.trim().toDoubleOrNull() }
                    if (vals.isNotEmpty()) {
                        onPicoRaw(slot, vals.toDoubleArray(), nowWall)
                    }
                    continue
                }
                val parts = trimmed.split(',', ';', ' ').map { it.trim() }.filter { it.isNotEmpty() }
                val brpm = parts.getOrNull(0)?.toDoubleOrNull()
                if (brpm != null && brpm in 0.0..80.0) {
                    val sample = if (parts.size >= 5) {
                        BreathSample(
                            tSec = 0.0, // overwritten with session elapsedSec in RecordingService
                            wallMs = nowWall,
                            brpm = brpm,
                            inhaleSec = parts[1].toDoubleOrNull(),
                            pauseInSec = parts[2].toDoubleOrNull(),
                            exhaleSec = parts[3].toDoubleOrNull(),
                            pauseOutSec = parts[4].toDoubleOrNull(),
                            rawStretch = parts.getOrNull(5)?.toDoubleOrNull()
                        )
                    } else {
                        BreathSample(
                            tSec = 0.0,
                            wallMs = nowWall,
                            brpm = brpm,
                            rawStretch = parts.getOrNull(1)?.toDoubleOrNull()
                        )
                    }
                    onBreath(slot, sample)
                }
            }
        } else if (uuid == POLAR_PMD_DATA && data.size >= 13) {
            if ((data[0].toInt() and 0xFF) != 0x00) return
            val sampleCount = (data.size - 10) / 3
            if (sampleCount <= 0) return
            val out = IntArray(sampleCount)
            var idx = 0
            var i = 10
            while (i + 2 < data.size && idx < sampleCount) {
                val b0 = data[i].toInt() and 0xFF
                val b1 = data[i + 1].toInt() and 0xFF
                val b2 = data[i + 2].toInt() and 0xFF
                var v = b0 or (b1 shl 8) or (b2 shl 16)
                if ((v and 0x800000) != 0) v = v or -0x1000000
                out[idx++] = v
                i += 3
            }
            if (idx > 0) onEcg(slot, out, nowWall)
        }
    }

    private fun scheduleReconnect() {
        val dev = device ?: return
        reconnectAttempt++
        val delayMs = minOf(15000L, 2000L * reconnectAttempt)
        onState(slot, "Reconnecting (#$reconnectAttempt)…", false, batteryPct, supportsEcg, false)
        mainHandler.postDelayed({
            if (manualDisconnect) return@postDelayed
            try {
                gatt?.close()
            } catch (_: Exception) {}
            gatt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                dev.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
            } else {
                dev.connectGatt(context, false, gattCallback)
            }
        }, delayMs)
    }
}
