package com.example.qubodpf

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

@SuppressLint("MissingPermission")
class MainActivity : AppCompatActivity() {

    private lateinit var manager: Elm327Manager
    private var btAdapter: BluetoothAdapter? = null
    private var bleScanner: BluetoothLeScanner? = null

    private var pairedDevices: List<BluetoothDevice> = emptyList()
    private val scannedBleDevices = linkedMapOf<String, BluetoothDevice>()
    private var displayedDevices: List<BluetoothDevice> = emptyList()

    private var isBleScanning = false
    private val scanHandler = Handler(Looper.getMainLooper())
    private var scanTimeoutRunnable: Runnable? = null

    private lateinit var spinner: Spinner
    private lateinit var bleRadio: RadioButton
    private lateinit var scanBleBtn: Button

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        refreshDeviceListForCurrentTransport()
    }

    private val bleScanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val dev = result.device ?: return
            val addr = dev.address ?: return
            if (!scannedBleDevices.containsKey(addr)) {
                scannedBleDevices[addr] = dev
                updateSpinnerDevices(scannedBleDevices.values.toList())
            }
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            var changed = false
            for (r in results) {
                val dev = r.device ?: continue
                val addr = dev.address ?: continue
                if (!scannedBleDevices.containsKey(addr)) {
                    scannedBleDevices[addr] = dev
                    changed = true
                }
            }
            if (changed) {
                updateSpinnerDevices(scannedBleDevices.values.toList())
            }
        }

        override fun onScanFailed(errorCode: Int) {
            isBleScanning = false
            scanBleBtn.text = "Scansiona BLE"
            Toast.makeText(
                this@MainActivity,
                "Errore scansione BLE (codice $errorCode)",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        manager = Elm327Manager(this, lifecycleScope)

        val btManager = getSystemService(BLUETOOTH_SERVICE) as BluetoothManager
        btAdapter = btManager.adapter
        bleScanner = btAdapter?.bluetoothLeScanner

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
        }

        val statusTv = TextView(this).apply { text = "Stato: Disconnesso" }
        spinner = Spinner(this)

        val transportGroup = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        val sppRadio = RadioButton(this).apply {
            text = "SPP (Classic)"
            id = 1
            isChecked = true
        }
        bleRadio = RadioButton(this).apply {
            text = "BLE"
            id = 2
        }
        transportGroup.addView(sppRadio)
        transportGroup.addView(bleRadio)

        scanBleBtn = Button(this).apply {
            text = "Scansiona BLE"
            isEnabled = false
        }

        val modeGroup = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        val torqueRadio = RadioButton(this).apply {
            text = "Modalità Torque"
            id = 11
            isChecked = true
        }
        val dpfRadio = RadioButton(this).apply {
            text = "Modalità DPF"
            id = 12
        }
        modeGroup.addView(torqueRadio)
        modeGroup.addView(dpfRadio)

        val headerInput = EditText(this).apply { hint = "Header DPF (es. 7E0)" }
        val cmdInput = EditText(this).apply { hint = "Comando / PID DPF (es. 221802)" }

        val connectBtn = Button(this).apply { text = "Connetti" }
        val pollBtn = Button(this).apply { text = "Avvia Lettura" }
        val stopBtn = Button(this).apply { text = "Stop" }

        val valuesTv = TextView(this).apply { text = "Valori: -" }
        val rawTv = TextView(this).apply { text = "Log raw: -" }

        listOf(
            statusTv, spinner, transportGroup, scanBleBtn, modeGroup,
            headerInput, cmdInput, connectBtn, pollBtn, stopBtn,
            valuesTv, rawTv
        ).forEach { root.addView(it) }

        setContentView(root)

        transportGroup.setOnCheckedChangeListener { _, checkedId ->
            val isBle = (checkedId == 2)
            scanBleBtn.isEnabled = isBle
            if (!isBle) {
                stopBleScan()
            }
            refreshDeviceListForCurrentTransport()
        }

        scanBleBtn.setOnClickListener {
            if (isBleScanning) {
                stopBleScan()
            } else {
                requestBtPermissionsAndStartBleScan()
            }
        }

        modeGroup.setOnCheckedChangeListener { _, checkedId ->
            manager.setMode(if (checkedId == 12) AppMode.DPF_CUSTOM else AppMode.TORQUE_STANDARD)
        }

        connectBtn.setOnClickListener {
            stopBleScan()
            val idx = spinner.selectedItemPosition
            val device = displayedDevices.getOrNull(idx) ?: return@setOnClickListener
            val type = if (bleRadio.isChecked) ConnectionType.BLE else ConnectionType.CLASSIC_SPP
            manager.connect(device, type)
        }

        pollBtn.setOnClickListener {
            val dpfCfg = DpfCommandConfig(
                headerHex = headerInput.text.toString().ifBlank { "7E0" },
                commandHex = cmdInput.text.toString().ifBlank { "010C" },
                parseBytes = { bytes ->
                    "Bytes: ${bytes.joinToString(" ") { it.toString(16).uppercase() }}"
                }
            )
            manager.startPolling(dpfCfg)
        }

        stopBtn.setOnClickListener {
            manager.stopPolling()
        }

        requestBtPermissionsAndLoad()

        lifecycleScope.launch {
            manager.state.collect { st ->
                statusTv.text = "Stato: ${st.statusText}"
                valuesTv.text =
                    "RPM: ${st.rpm ?: "-"} | Vel: ${st.speedKmh ?: "-"} | Acqua: ${st.coolantC ?: "-"} | DPF: ${st.dpfReading}"
                rawTv.text = "Log raw: ${st.lastRawResponse}"
            }
        }
    }

    private fun requiredBluetoothPermissions(): List<String> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT
            )
        } else {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
    }

    private fun requestBtPermissionsAndLoad() {
        val missing = requiredBluetoothPermissions()
        if (missing.isEmpty()) {
            refreshDeviceListForCurrentTransport()
        } else {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun requestBtPermissionsAndStartBleScan() {
        val missing = requiredBluetoothPermissions()
        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
            return
        }
        startBleScan(durationMs = 10_000L)
    }

    private fun refreshDeviceListForCurrentTransport() {
        if (bleRadio.isChecked) {
            updateSpinnerDevices(scannedBleDevices.values.toList())
        } else {
            pairedDevices = btAdapter?.bondedDevices?.toList().orEmpty()
            updateSpinnerDevices(pairedDevices)
        }
    }

    private fun startBleScan(durationMs: Long) {
        val adapter = btAdapter
        if (adapter == null || !adapter.isEnabled) {
            Toast.makeText(this, "Attiva prima il Bluetooth", Toast.LENGTH_SHORT).show()
            return
        }
        val scanner = bleScanner ?: adapter.bluetoothLeScanner
        if (scanner == null) {
            Toast.makeText(this, "Scanner BLE non disponibile", Toast.LENGTH_SHORT).show()
            return
        }

        stopBleScan()
        scannedBleDevices.clear()
        updateSpinnerDevices(emptyList())

        isBleScanning = true
        scanBleBtn.text = "Ferma BLE"
        scanner.startScan(bleScanCallback)

        val timeout = Runnable { stopBleScan() }
        scanTimeoutRunnable = timeout
        scanHandler.postDelayed(timeout, durationMs)
    }

    private fun stopBleScan() {
        scanTimeoutRunnable?.let { scanHandler.removeCallbacks(it) }
        scanTimeoutRunnable = null
        if (isBleScanning) {
            runCatching {
                (bleScanner ?: btAdapter?.bluetoothLeScanner)?.stopScan(bleScanCallback)
            }
            isBleScanning = false
        }
        if (::scanBleBtn.isInitialized) {
            scanBleBtn.text = "Scansiona BLE"
        }
    }

    private fun updateSpinnerDevices(devices: List<BluetoothDevice>) {
        displayedDevices = devices
        val labels = devices.map { dev ->
            val name = dev.name?.takeIf { it.isNotBlank() } ?: "Dispositivo BLE"
            "$name (${dev.address})"
        }
        spinner.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            labels
        )
    }

    override fun onDestroy() {
        stopBleScan()
        manager.disconnect()
        super.onDestroy()
    }
}
