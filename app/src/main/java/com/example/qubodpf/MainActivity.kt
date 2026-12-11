package com.example.qubodpf

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

@SuppressLint("MissingPermission")
class MainActivity : AppCompatActivity() {

    private lateinit var manager: Elm327Manager
    private var pairedDevices: List<BluetoothDevice> = emptyList()

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { loadPairedDevices() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        manager = Elm327Manager(this, lifecycleScope)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
        }

        val statusTv = TextView(this).apply { text = "Stato: Disconnesso" }
        val spinner = Spinner(this)
        val transportGroup = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        val sppRadio = RadioButton(this).apply { text = "SPP (Classic)"; id = 1; isChecked = true }
        val bleRadio = RadioButton(this).apply { text = "BLE"; id = 2 }
        transportGroup.addView(sppRadio)
        transportGroup.addView(bleRadio)

        val modeGroup = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        val torqueRadio = RadioButton(this).apply { text = "Modalità Torque"; id = 11; isChecked = true }
        val dpfRadio = RadioButton(this).apply { text = "Modalità DPF"; id = 12 }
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
            statusTv, spinner, transportGroup, modeGroup,
            headerInput, cmdInput, connectBtn, pollBtn, stopBtn,
            valuesTv, rawTv
        ).forEach { root.addView(it) }

        setContentView(root)

        modeGroup.setOnCheckedChangeListener { _, checkedId ->
            manager.setMode(if (checkedId == 12) AppMode.DPF_CUSTOM else AppMode.TORQUE_STANDARD)
        }

        connectBtn.setOnClickListener {
            val idx = spinner.selectedItemPosition
            val device = pairedDevices.getOrNull(idx) ?: return@setOnClickListener
            val type = if (bleRadio.isChecked) ConnectionType.BLE else ConnectionType.CLASSIC_SPP
            manager.connect(device, type)
        }

        pollBtn.setOnClickListener {
            val dpfCfg = DpfCommandConfig(
                headerHex = headerInput.text.toString().ifBlank { "7E0" },
                commandHex = cmdInput.text.toString().ifBlank { "010C" },
                parseBytes = { bytes -> "Bytes: ${bytes.joinToString(" ") { it.toString(16).uppercase() }}" }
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
                valuesTv.text = "RPM: ${st.rpm ?: "-"} | Vel: ${st.speedKmh ?: "-"} | Acqua: ${st.coolantC ?: "-"} | DPF: ${st.dpfReading}"
                rawTv.text = "Log raw: ${st.lastRawResponse}"
            }
        }
    }

    private fun requestBtPermissionsAndLoad() {
        val needed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }

        if (needed.isEmpty()) {
            loadPairedDevices()
        } else {
            permissionLauncher.launch(needed.toTypedArray())
        }
    }

    private fun loadPairedDevices() {
        val btManager = getSystemService(BLUETOOTH_SERVICE) as BluetoothManager
        val adapter: BluetoothAdapter? = btManager.adapter
        pairedDevices = adapter?.bondedDevices?.toList().orEmpty()
        val labels = pairedDevices.map { "${it.name ?: "Senza nome"} (${it.address})" }
        val spinner = findViewById<Spinner>(android.R.id.content)
        // Usa il primo Spinner della gerarchia
        val root = window.decorView.findViewById<android.view.ViewGroup>(android.R.id.content).getChildAt(0) as LinearLayout
        val sp = (0 until root.childCount).map { root.getChildAt(it) }.filterIsInstance<Spinner>().firstOrNull()
        sp?.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, labels)
    }

    override fun onDestroy() {
        manager.disconnect()
        super.onDestroy()
    }
}