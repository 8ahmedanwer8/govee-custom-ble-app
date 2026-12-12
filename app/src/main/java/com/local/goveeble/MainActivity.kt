package com.local.goveeble

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.TimePicker
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.materialswitch.MaterialSwitch
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var store: ScheduleStore
    private lateinit var ble: GoveeBleManager
    private val bleExecutor = Executors.newSingleThreadExecutor()

    private lateinit var tvStatus: TextView
    private lateinit var tvBulbName: TextView
    private lateinit var cardBatteryWarning: MaterialCardView
    private lateinit var tvBrightnessLabel: TextView
    private lateinit var seekBrightness: SeekBar
    private lateinit var tvKelvinLabel: TextView
    private lateinit var seekKelvin: SeekBar
    private lateinit var colorWheel: ColorWheelView
    private lateinit var viewColorPreview: View
    private lateinit var colorPresetsRow: LinearLayout
    private lateinit var timersContainer: LinearLayout
    private lateinit var tvEmptyTimers: TextView
    private var lastWheelSendMs = 0L

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val denied = results.filterValues { !it }.keys
        if (denied.isNotEmpty()) {
            setStatus("Permissions needed for Bluetooth/timers: ${denied.joinToString()}")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        store = ScheduleStore(this)
        ble = GoveeBleManager(this)

        bindViews()
        setupColorPresets()
        setupControls()
        requestNeededPermissions()
        refreshBulbHeader()
        refreshTimersList()
        AlarmScheduler.scheduleAll(this)
    }

    override fun onResume() {
        super.onResume()
        updateBatteryBanner()
    }

    override fun onStop() {
        ble.disconnectSession()
        super.onStop()
    }

    override fun onDestroy() {
        ble.stopScan()
        ble.disconnectSession()
        bleExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun bindViews() {
        tvStatus = findViewById(R.id.tvStatus)
        tvBulbName = findViewById(R.id.tvBulbName)
        cardBatteryWarning = findViewById(R.id.cardBatteryWarning)
        tvBrightnessLabel = findViewById(R.id.tvBrightnessLabel)
        seekBrightness = findViewById(R.id.seekBrightness)
        tvKelvinLabel = findViewById(R.id.tvKelvinLabel)
        seekKelvin = findViewById(R.id.seekKelvin)
        colorWheel = findViewById(R.id.colorWheel)
        viewColorPreview = findViewById(R.id.viewColorPreview)
        colorPresetsRow = findViewById(R.id.colorPresetsRow)
        timersContainer = findViewById(R.id.timersContainer)
        tvEmptyTimers = findViewById(R.id.tvEmptyTimers)

        findViewById<MaterialButton>(R.id.btnScan).setOnClickListener { openScanDialog() }
        findViewById<MaterialButton>(R.id.btnOn).setOnClickListener {
            sendPackets(listOf(GoveeProtocol.power(true)), "Turned ON")
        }
        findViewById<MaterialButton>(R.id.btnOff).setOnClickListener {
            sendPackets(listOf(GoveeProtocol.power(false)), "Turned OFF")
        }
        findViewById<MaterialButton>(R.id.btnAddTimer).setOnClickListener { openAddTimerDialog() }
        findViewById<MaterialButton>(R.id.btnDisableBatteryOpt).setOnClickListener {
            requestBatteryOptimizationExemption()
        }
    }

    private fun setupColorPresets() {
        val presets = listOf(
            Color.rgb(255, 59, 48),   // Red
            Color.rgb(255, 149, 0),   // Orange
            Color.rgb(255, 204, 0),   // Yellow
            Color.rgb(52, 199, 89),   // Green
            Color.rgb(50, 173, 230),  // Cyan
            Color.rgb(0, 122, 255),   // Blue
            Color.rgb(175, 82, 222),  // Purple
            Color.rgb(255, 45, 85)    // Pink
        )

        val sizePx = (34 * resources.displayMetrics.density).toInt()
        val marginPx = (5 * resources.displayMetrics.density).toInt()

        presets.forEach { colorInt ->
            val dot = View(this).apply {
                layoutParams = LinearLayout.LayoutParams(sizePx, sizePx).apply {
                    setMargins(marginPx, 0, marginPx, 0)
                }
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(colorInt)
                    setStroke(2, Color.argb(90, 255, 255, 255))
                }
                setOnClickListener {
                    colorWheel.setColor(colorInt)
                    updateColorPreview(colorInt)
                    sendPackets(listOf(GoveeProtocol.rgb(colorInt)), "Color updated")
                }
            }
            colorPresetsRow.addView(dot)
        }
    }

    private fun setupControls() {
        seekBrightness.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                val pct = progress.coerceAtLeast(1)
                tvBrightnessLabel.text = "Brightness: $pct%"
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {
                val pct = (sb?.progress ?: 80).coerceAtLeast(1)
                sendPackets(listOf(GoveeProtocol.brightness(pct)), "Brightness: $pct%")
            }
        })

        seekKelvin.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                val k = 2700 + progress * 100
                tvKelvinLabel.text = "White Temp: ${k}K"
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {
                val k = 2700 + (sb?.progress ?: 3) * 100
                sendPackets(listOf(GoveeProtocol.whiteKelvin(k)), "White: ${k}K")
            }
        })

        findViewById<MaterialButton>(R.id.btnWarm).setOnClickListener {
            seekKelvin.progress = 0
            sendPackets(listOf(GoveeProtocol.whiteKelvin(2700)), "Warm White (2700K)")
        }
        findViewById<MaterialButton>(R.id.btnNeutral).setOnClickListener {
            seekKelvin.progress = 13
            sendPackets(listOf(GoveeProtocol.whiteKelvin(4000)), "Neutral White (4000K)")
        }
        findViewById<MaterialButton>(R.id.btnDaylight).setOnClickListener {
            seekKelvin.progress = 38
            sendPackets(listOf(GoveeProtocol.whiteKelvin(6500)), "Daylight (6500K)")
        }

        updateColorPreview(colorWheel.getCurrentColor())
        colorWheel.onColorChanged = { colorInt, isFinal ->
            updateColorPreview(colorInt)
            val now = System.currentTimeMillis()
            if (isFinal || now - lastWheelSendMs >= 160L) {
                lastWheelSendMs = now
                sendPackets(
                    listOf(GoveeProtocol.rgb(colorInt)),
                    String.format("Color #%06X", 0xFFFFFF and colorInt)
                )
            }
        }
    }

    private fun openScanDialog() {
        if (!hasBlePermissions()) {
            requestNeededPermissions()
            return
        }
        if (!ble.isBluetoothEnabled()) {
            Toast.makeText(this, "Turn on Bluetooth first", Toast.LENGTH_SHORT).show()
            return
        }

        val devices = mutableListOf<ScannedBulb>()
        val labels = mutableListOf<String>()
        val adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, labels)

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
        }
        val statusText = TextView(this).apply { text = "Scanning for Govee bulbs..." }
        val showAllCheck = CheckBox(this).apply { text = "Show all Bluetooth devices" }
        container.addView(statusText)
        container.addView(showAllCheck)

        var dialog: AlertDialog? = null

        fun runScan(showAll: Boolean) {
            devices.clear()
            labels.clear()
            adapter.notifyDataSetChanged()
            statusText.text = "Scanning..."
            ble.startScan(
                showAllDevices = showAll,
                durationMs = 10_000L,
                onDeviceFound = { bulb ->
                    val existingIdx = devices.indexOfFirst { it.address == bulb.address }
                    val label = "${bulb.name}\n${bulb.address} (${bulb.rssi} dBm)"
                    if (existingIdx >= 0) {
                        devices[existingIdx] = bulb
                        labels[existingIdx] = label
                    } else {
                        devices.add(bulb)
                        labels.add(label)
                    }
                    adapter.notifyDataSetChanged()
                },
                onScanFinished = {
                    statusText.text = if (devices.isEmpty()) {
                        "No Govee bulbs found. Try 'Show all Bluetooth devices' or power-cycle the bulb."
                    } else {
                        "Tap your bulb to select it:"
                    }
                }
            )
        }

        showAllCheck.setOnCheckedChangeListener { _, isChecked -> runScan(isChecked) }

        dialog = AlertDialog.Builder(this)
            .setTitle("Select Govee Bulb")
            .setCustomTitle(container)
            .setAdapter(adapter) { _, which ->
                val chosen = devices[which]
                store.bulbName = chosen.name
                store.bulbAddress = chosen.address
                ble.stopScan()
                refreshBulbHeader()
                setStatus("Selected ${chosen.name}")
            }
            .setNegativeButton("Cancel") { _, _ -> ble.stopScan() }
            .setOnDismissListener { ble.stopScan() }
            .show()

        runScan(false)
    }

    private fun openAddTimerDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_add_timer, null)
        val timePicker = view.findViewById<TimePicker>(R.id.timePicker)
        val rgAction = view.findViewById<RadioGroup>(R.id.rgAction)
        val onOptionsLayout = view.findViewById<LinearLayout>(R.id.onOptionsLayout)
        val tvBright = view.findViewById<TextView>(R.id.tvDialogBrightness)
        val seekBright = view.findViewById<SeekBar>(R.id.seekDialogBrightness)
        val tvKelvin = view.findViewById<TextView>(R.id.tvDialogKelvin)
        val seekKel = view.findViewById<SeekBar>(R.id.seekDialogKelvin)
        val spinnerRepeat = view.findViewById<Spinner>(R.id.spinnerRepeat)

        val repeatLabels = listOf("Every day", "Weekdays (Mon–Fri)", "Weekends (Sat–Sun)", "Once")
        val repeatMasks = listOf(0x7F, 0x3E, 0x41, 0x00)
        spinnerRepeat.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, repeatLabels)

        rgAction.setOnCheckedChangeListener { _, checkedId ->
            onOptionsLayout.visibility = if (checkedId == R.id.rbTurnOn) View.VISIBLE else View.GONE
        }

        seekBright.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, u: Boolean) {
                tvBright.text = "Brightness: ${p.coerceAtLeast(1)}%"
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        seekKel.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, u: Boolean) {
                val k = 2700 + p * 100
                tvKelvin.text = "White Temp: ${k}K"
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        AlertDialog.Builder(this)
            .setTitle("Add Timer")
            .setView(view)
            .setPositiveButton("Save") { _, _ ->
                val powerOn = rgAction.checkedRadioButtonId == R.id.rbTurnOn
                val schedule = BulbSchedule(
                    id = store.nextId(),
                    enabled = true,
                    hour = timePicker.hour,
                    minute = timePicker.minute,
                    daysMask = repeatMasks[spinnerRepeat.selectedItemPosition],
                    powerOn = powerOn,
                    brightness = seekBright.progress.coerceAtLeast(1),
                    mode = LightMode.WHITE,
                    kelvin = 2700 + seekKel.progress * 100
                )
                val list = store.getSchedules()
                list.add(schedule)
                store.saveSchedules(list)
                AlarmScheduler.scheduleOne(this, schedule)
                refreshTimersList()
                setStatus("Timer set for ${schedule.formattedTime()}")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun refreshTimersList() {
        timersContainer.removeAllViews()
        val schedules = store.getSchedules()
        tvEmptyTimers.visibility = if (schedules.isEmpty()) View.VISIBLE else View.GONE

        val inflater = LayoutInflater.from(this)
        schedules.forEach { schedule ->
            val row = inflater.inflate(R.layout.item_schedule, timersContainer, false)
            row.findViewById<TextView>(R.id.tvTimerTime).text = schedule.formattedTime()
            row.findViewById<TextView>(R.id.tvTimerDetails).text =
                "${schedule.formattedDays()} • ${schedule.actionSummary()}"

            val sw = row.findViewById<MaterialSwitch>(R.id.switchTimerEnabled)
            sw.isChecked = schedule.enabled
            sw.setOnCheckedChangeListener { _, isChecked ->
                val updated = store.getSchedules().map {
                    if (it.id == schedule.id) it.copy(enabled = isChecked) else it
                }
                store.saveSchedules(updated)
                val target = updated.first { it.id == schedule.id }
                if (isChecked) AlarmScheduler.scheduleOne(this, target)
                else AlarmScheduler.cancelOne(this, target.id)
            }

            row.findViewById<ImageButton>(R.id.btnDeleteTimer).setOnClickListener {
                AlarmScheduler.cancelOne(this, schedule.id)
                val remaining = store.getSchedules().filterNot { it.id == schedule.id }
                store.saveSchedules(remaining)
                refreshTimersList()
            }

            timersContainer.addView(row)
        }
    }

    private fun sendPackets(packets: List<ByteArray>, successMsg: String) {
        val mac = store.bulbAddress
        if (mac.isNullOrBlank()) {
            Toast.makeText(this, "Tap Scan to select your Govee bulb first", Toast.LENGTH_SHORT).show()
            return
        }
        if (!hasBlePermissions()) {
            requestNeededPermissions()
            return
        }
        setStatus("Sending...")
        bleExecutor.execute {
            val ok = ble.sendWithSessionBlocking(mac, packets, timeoutSeconds = 10L)
            runOnUiThread {
                setStatus(if (ok) successMsg else "Could not reach bulb over Bluetooth")
            }
        }
    }

    private fun refreshBulbHeader() {
        val name = store.bulbName
        val mac = store.bulbAddress
        if (mac.isNullOrBlank()) {
            tvBulbName.text = "No bulb paired"
            setStatus("Tap Scan to find your Govee H6008 bulb")
        } else {
            tvBulbName.text = name ?: "Govee Bulb"
            setStatus("Ready • $mac")
        }
    }

    private fun updateColorPreview(colorInt: Int) {
        viewColorPreview.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(colorInt)
            setStroke(3, Color.argb(120, 255, 255, 255))
        }
    }

    private fun setStatus(msg: String) {
        tvStatus.text = msg
    }

    private fun hasBlePermissions(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun requestNeededPermissions() {
        val perms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms.add(Manifest.permission.BLUETOOTH_SCAN)
            perms.add(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            perms.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun updateBatteryBanner() {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        val ignoring = pm.isIgnoringBatteryOptimizations(packageName)
        cardBatteryWarning.visibility = if (ignoring) View.GONE else View.VISIBLE
    }

    @SuppressLint("BatteryLife")
    private fun requestBatteryOptimizationExemption() {
        try {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }
}
