package com.example.qubodpf

import android.annotation.SuppressLint
import android.bluetooth.*
import android.content.Context
import android.os.Build
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

enum class ConnectionType {
    CLASSIC_SPP,
    BLE
}

enum class AppMode {
    TORQUE_STANDARD,
    DPF_CUSTOM
}

data class DpfCommandConfig(
    val headerHex: String,
    val commandHex: String,
    val parseBytes: (List<Int>) -> String
)

data class DiagnosticState(
    val isConnected: Boolean = false,
    val statusText: String = "Disconnesso",
    val mode: AppMode = AppMode.TORQUE_STANDARD,
    val rpm: Int? = null,
    val speedKmh: Int? = null,
    val coolantC: Int? = null,
    val dpfReading: String = "N/D",
    val lastRawResponse: String = ""
)

private interface Transport {
    suspend fun connect(device: BluetoothDevice): Boolean
    suspend fun sendAndReadUntilPrompt(command: String, timeoutMs: Long = 2500L): String
    fun close()
}

@SuppressLint("MissingPermission")
private class ClassicSppTransport : Transport {
    companion object {
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    }

    private var socket: BluetoothSocket? = null
    private var input: InputStream? = null
    private var output: OutputStream? = null

    override suspend fun connect(device: BluetoothDevice): Boolean = withContext(Dispatchers.IO) {
        close()
        try {
            val s = device.createRfcommSocketToServiceRecord(SPP_UUID)
            s.connect()
            socket = s
            input = s.inputStream
            output = s.outputStream
            true
        } catch (_: IOException) {
            close()
            false
        }
    }

    override suspend fun sendAndReadUntilPrompt(
        command: String,
        timeoutMs: Long
    ): String = withContext(Dispatchers.IO) {
        val out = output ?: return@withContext ""
        val inp = input ?: return@withContext ""

        while (inp.available() > 0) {
            inp.read()
        }

        out.write((command.trim() + "\r").toByteArray(Charsets.US_ASCII))
        out.flush()

        val sb = StringBuilder()
        val start = System.currentTimeMillis()
        val buffer = ByteArray(256)

        while (System.currentTimeMillis() - start < timeoutMs) {
            if (inp.available() > 0) {
                val read = inp.read(buffer)
                if (read > 0) {
                    val chunk = String(buffer, 0, read, Charsets.US_ASCII)
                    sb.append(chunk)
                    if (sb.contains('>')) break
                }
            } else {
                delay(25)
            }
        }
        sb.toString()
    }

    override fun close() {
        runCatching { input?.close() }
        runCatching { output?.close() }
        runCatching { socket?.close() }
        input = null
        output = null
        socket = null
    }
}

@SuppressLint("MissingPermission")
private class BleGattTransport(private val context: Context) : Transport {
    companion object {
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")
        val KNOWN_NOTIFY_UUIDS = setOf(
            UUID.fromString("0000fff1-0000-1000-8000-00805F9B34FB"),
            UUID.fromString("0000ffe1-0000-1000-8000-00805F9B34FB")
        )
        val KNOWN_WRITE_UUIDS = setOf(
            UUID.fromString("0000fff2-0000-1000-8000-00805F9B34FB"),
            UUID.fromString("0000ffe1-0000-1000-8000-00805F9B34FB")
        )
    }

    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private var notifyChar: BluetoothGattCharacteristic? = null

    private var servicesDiscoveredDeferred: CompletableDeferred<Boolean>? = null
    private var responseDeferred: CompletableDeferred<String>? = null
    private val responseBuffer = StringBuilder()

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                gatt.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                servicesDiscoveredDeferred?.complete(false)
                responseDeferred?.complete(responseBuffer.toString())
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                servicesDiscoveredDeferred?.complete(false)
                return
            }
            val allChars = gatt.services.flatMap { it.characteristics }
            notifyChar = allChars.firstOrNull { it.uuid in KNOWN_NOTIFY_UUIDS }
                ?: allChars.firstOrNull {
                    val p = it.properties
                    (p and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0 ||
                        (p and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0
                }
            writeChar = allChars.firstOrNull { it.uuid in KNOWN_WRITE_UUIDS }
                ?: allChars.firstOrNull {
                    val p = it.properties
                    (p and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0 ||
                        (p and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
                }

            val nChar = notifyChar
            if (nChar != null) {
                gatt.setCharacteristicNotification(nChar, true)
                val descriptor = nChar.getDescriptor(CCCD_UUID)
                if (descriptor != null) {
                    val value = if ((nChar.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0) {
                        BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                    } else {
                        BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        gatt.writeDescriptor(descriptor, value)
                    } else {
                        @Suppress("DEPRECATION")
                        descriptor.value = value
                        @Suppress("DEPRECATION")
                        gatt.writeDescriptor(descriptor)
                    }
                }
            }
            servicesDiscoveredDeferred?.complete(writeChar != null && notifyChar != null)
        }

        @Deprecated("Deprecated in Android 13")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            @Suppress("DEPRECATION")
            appendBytes(characteristic.value)
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            appendBytes(value)
        }
    }

    private fun appendBytes(bytes: ByteArray?) {
        if (bytes == null || bytes.isEmpty()) return
        val chunk = String(bytes, Charsets.US_ASCII)
        synchronized(responseBuffer) {
            responseBuffer.append(chunk)
            if (responseBuffer.contains('>')) {
                responseDeferred?.complete(responseBuffer.toString())
            }
        }
    }

    override suspend fun connect(device: BluetoothDevice): Boolean {
        close()
        val deferred = CompletableDeferred<Boolean>()
        servicesDiscoveredDeferred = deferred
        gatt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        } else {
            @Suppress("DEPRECATION")
            device.connectGatt(context, false, gattCallback)
        }
        return withTimeoutOrNull(8000L) { deferred.await() } ?: false
    }

    override suspend fun sendAndReadUntilPrompt(
        command: String,
        timeoutMs: Long
    ): String {
        val wChar = writeChar ?: return ""
        val currentGatt = gatt ?: return ""

        synchronized(responseBuffer) {
            responseBuffer.clear()
        }
        val deferred = CompletableDeferred<String>()
        responseDeferred = deferred

        val payload = (command.trim() + "\r").toByteArray(Charsets.US_ASCII)
        val writeType = if ((wChar.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            currentGatt.writeCharacteristic(wChar, payload, writeType)
        } else {
            @Suppress("DEPRECATION")
            wChar.writeType = writeType
            @Suppress("DEPRECATION")
            wChar.value = payload
            @Suppress("DEPRECATION")
            currentGatt.writeCharacteristic(wChar)
        }

        return withTimeoutOrNull(timeoutMs) { deferred.await() } ?: synchronized(responseBuffer) {
            responseBuffer.toString()
        }
    }

    override fun close() {
        runCatching { gatt?.disconnect() }
        runCatching { gatt?.close() }
        gatt = null
        writeChar = null
        notifyChar = null
        servicesDiscoveredDeferred = null
        responseDeferred = null
    }
}

class Elm327Manager(
    private val context: Context,
    private val scope: CoroutineScope
) {
    private val ioMutex = Mutex()
    private var transport: Transport? = null
    private var pollingJob: Job? = null

    private val _state = MutableStateFlow(DiagnosticState())
    val state: StateFlow<DiagnosticState> = _state

    fun setMode(mode: AppMode) {
        _state.value = _state.value.copy(mode = mode)
    }

    fun connect(device: BluetoothDevice, type: ConnectionType) {
        scope.launch {
            stopPolling()
            ioMutex.withLock {
                transport?.close()
                val newTransport = when (type) {
                    ConnectionType.CLASSIC_SPP -> ClassicSppTransport()
                    ConnectionType.BLE -> BleGattTransport(context)
                }
                _state.value = _state.value.copy(statusText = "Connessione in corso...")
                val ok = newTransport.connect(device)
                if (!ok) {
                    newTransport.close()
                    transport = null
                    _state.value = _state.value.copy(
                        isConnected = false,
                        statusText = "Connessione fallita"
                    )
                    return@launch
                }

                transport = newTransport
                initializeElm327(newTransport)
                _state.value = _state.value.copy(
                    isConnected = true,
                    statusText = "Connesso (${type.name})"
                )
            }
        }
    }

    fun startPolling(dpfConfig: DpfCommandConfig? = null) {
        if (pollingJob?.isActive == true) return
        pollingJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                when (_state.value.mode) {
                    AppMode.TORQUE_STANDARD -> pollTorqueStandard()
                    AppMode.DPF_CUSTOM -> dpfConfig?.let { pollDpfCustom(it) }
                }
                delay(700L)
            }
        }
    }

    fun stopPolling() {
        pollingJob?.cancel()
        pollingJob = null
    }

    private suspend fun initializeElm327(t: Transport) {
        val initCommands = listOf("ATZ", "ATE0", "ATL0", "ATS0", "ATSP0")
        for (cmd in initCommands) {
            t.sendAndReadUntilPrompt(cmd, timeoutMs = if (cmd == "ATZ") 3000L else 1500L)
            delay(120L)
        }
    }

    private suspend fun pollTorqueStandard() = ioMutex.withLock {
        val t = transport ?: return@withLock

        val rpmRaw = t.sendAndReadUntilPrompt("010C")
        val rpmBytes = extractHexBytesAfter(rpmRaw, "41", "0C")
        val rpm = if (rpmBytes.size >= 2) ((rpmBytes[0] * 256) + rpmBytes[1]) / 4 else _state.value.rpm

        val speedRaw = t.sendAndReadUntilPrompt("010D")
        val speedBytes = extractHexBytesAfter(speedRaw, "41", "0D")
        val speed = if (speedBytes.isNotEmpty()) speedBytes[0] else _state.value.speedKmh

        val coolRaw = t.sendAndReadUntilPrompt("0105")
        val coolBytes = extractHexBytesAfter(coolRaw, "41", "05")
        val cool = if (coolBytes.isNotEmpty()) coolBytes[0] - 40 else _state.value.coolantC

        _state.value = _state.value.copy(
            rpm = rpm,
            speedKmh = speed,
            coolantC = cool,
            lastRawResponse = listOf(rpmRaw, speedRaw, coolRaw).joinToString(" | ") { cleanText(it) }
        )
    }

    private suspend fun pollDpfCustom(config: DpfCommandConfig) = ioMutex.withLock {
        val t = transport ?: return@withLock
        t.sendAndReadUntilPrompt("ATSH ${config.headerHex}")
        val raw = t.sendAndReadUntilPrompt(config.commandHex)
        val cleaned = cleanText(raw)
        val hexTokens = Regex("[0-9A-Fa-f]{2}")
            .findAll(cleaned.replace(">", ""))
            .map { it.value.toInt(16) }
            .toList()

        val formatted = runCatching { config.parseBytes(hexTokens) }
            .getOrElse { "Errore parsing" }

        _state.value = _state.value.copy(
            dpfReading = formatted,
            lastRawResponse = cleaned
        )
    }

    private fun cleanText(raw: String): String =
        raw.replace("\r", " ")
            .replace("\n", " ")
            .replace(">", "")
            .trim()

    private fun extractHexBytesAfter(raw: String, modeResp: String, pid: String): List<Int> {
        val tokens = Regex("[0-9A-Fa-f]{2}")
            .findAll(cleanText(raw))
            .map { it.value.uppercase() }
            .toList()
        val idx = tokens.indexOfFirst { i ->
            i == modeResp.uppercase() && tokens.getOrNull(tokens.indexOf(i) + 1) == pid.uppercase()
        }
        if (idx == -1) return emptyList()
        return tokens.drop(idx + 2).map { it.toInt(16) }
    }

    fun disconnect() {
        stopPolling()
        scope.launch(Dispatchers.IO) {
            ioMutex.withLock {
                transport?.close()
                transport = null
            }
            _state.value = _state.value.copy(isConnected = false, statusText = "Disconnesso")
        }
    }
}