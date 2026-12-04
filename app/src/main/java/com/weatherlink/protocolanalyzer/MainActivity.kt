package com.weatherlink.protocolanalyzer

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import com.hoho.android.usbserial.util.SerialInputOutputManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors

data class MacroSlot(
    var checked: Boolean,
    var name: String,
    var mode: String,
    var command: String,
    var crc: String,
    var eol: String
)

class MainActivity : AppCompatActivity(), SerialInputOutputManager.Listener {

    companion object {
        private const val ACTION_USB_PERMISSION = "com.weatherlink.protocolanalyzer.USB_PERMISSION"
        private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    }

    private lateinit var usbManager: UsbManager
    private var serialPort: UsbSerialPort? = null
    private var ioManager: SerialInputOutputManager? = null

    private var bluetoothAdapter: BluetoothAdapter? = null
    private var btSocket: BluetoothSocket? = null
    private var btInputStream: InputStream? = null
    private var btOutputStream: OutputStream? = null
    private var btReadThread: Thread? = null
    @Volatile private var isBtConnected = false
    private val pairedDevicesList = mutableListOf<BluetoothDevice>()

    private lateinit var tvStatus: TextView
    private lateinit var btnConnect: Button
    private lateinit var spConnType: Spinner
    private lateinit var llUsbControls: LinearLayout
    private lateinit var llBtControls: LinearLayout
    private lateinit var spBtDevice: Spinner
    private lateinit var btnRefreshBt: Button

    private lateinit var spBaud: Spinner
    private lateinit var spDataBits: Spinner
    private lateinit var spParity: Spinner
    private lateinit var spStopBits: Spinner
    private lateinit var tvLogConsole: TextView
    private lateinit var svLog: ScrollView
    private lateinit var rgMode: RadioGroup
    private lateinit var spCrc: Spinner
    private lateinit var spEol: Spinner
    private lateinit var etPayload: EditText
    private lateinit var tvPreview: TextView
    private lateinit var etPollMs: EditText
    private lateinit var cbMacroSeq: CheckBox
    private lateinit var btnPollToggle: Button
    private lateinit var tvPollCount: TextView
    private lateinit var tvDecoder: TextView

    private val handler = Handler(Looper.getMainLooper())
    private var isPolling = false
    private var pollCounter = 0
    private var macroCursor = 0

    private val btPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { perms ->
        val connectGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms[Manifest.permission.BLUETOOTH_CONNECT] == true
        } else {
            perms.values.all { it }
        }
        if (connectGranted) {
            refreshPairedBluetoothDevices()
        } else {
            appendLog("SYS", "블루투스(근처 기기) 권한이 거부되어 기기 목록을 불러올 수 없습니다.".toByteArray())
        }
    }

    private val openJsonLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            loadSlotsFromJsonUri(uri)
        }
    }

    private val saveJsonLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri: Uri? ->
        if (uri != null) {
            saveSlotsToJsonUri(uri)
        }
    }

    private val slots = mutableListOf(
        MacroSlot(true,  "Modbus03", "HEX",   "01 03 00 00 00 02", "CRC-16 (Modbus LE)", "None"),
        MacroSlot(true,  "PW1요청",  "ASCII", "{STX}PW 1{ETX}",   "None",               "CRLF (0D0A)"),
        MacroSlot(false, "ENQ폴링",  "ASCII", "{ENQ}01",         "None",               "CRLF (0D0A)"),
        MacroSlot(false, "Reg04",    "HEX",   "01 04 00 00 00 01", "CRC-16 (Modbus LE)", "None"),
        MacroSlot(false, "전체조회", "ASCII", "READ ALL",        "None",               "CRLF (0D0A)"),
        MacroSlot(false, "상태조회", "ASCII", "{STX}STATUS{ETX}","None",               "CRLF (0D0A)"),
        MacroSlot(false, "풍향풍속", "HEX",   "02 03 00 00 00 02", "CRC-16 (Modbus LE)", "None"),
        MacroSlot(false, "온습도",   "HEX",   "03 03 00 00 00 02", "CRC-16 (Modbus LE)", "None"),
        MacroSlot(false, "장비리셋", "ASCII", "{STX}RESET{ETX}", "None",               "CR (0D)"),
        MacroSlot(false, "예비10",   "ASCII", "",                "None",               "None")
    )

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_USB_PERMISSION -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    val device: UsbDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                    }
                    if (granted && device != null) {
                        openUsbDevice(device)
                    } else {
                        appendLog("SYS", "USB 권한이 거부되었습니다.".toByteArray())
                    }
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    if (serialPort != null) {
                        disconnectAll()
                        appendLog("SYS", "USB 케이블이 분리되었습니다.".toByteArray())
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
        val btManager = getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        bluetoothAdapter = btManager?.adapter

        bindViews()
        setupSpinners()
        setupTokenButtons()
        setupMacroSlotViews()
        registerUsbReceiver()
        updatePreview()
        appendLog("SYS", "Android USB & Bluetooth 프로토콜 분석기 준비 완료 (개발: 이주호 / 웨더링크)".toByteArray())
    }

    private fun isConnected(): Boolean = (serialPort != null) || isBtConnected

    private fun isBluetoothMode(): Boolean = spConnType.selectedItemPosition == 1

    private fun bindViews() {
        tvStatus = findViewById(R.id.tvStatus)
        btnConnect = findViewById(R.id.btnConnect)
        spConnType = findViewById(R.id.spConnType)
        llUsbControls = findViewById(R.id.llUsbControls)
        llBtControls = findViewById(R.id.llBtControls)
        spBtDevice = findViewById(R.id.spBtDevice)
        btnRefreshBt = findViewById(R.id.btnRefreshBt)

        spBaud = findViewById(R.id.spBaud)
        spDataBits = findViewById(R.id.spDataBits)
        spParity = findViewById(R.id.spParity)
        spStopBits = findViewById(R.id.spStopBits)
        tvLogConsole = findViewById(R.id.tvLogConsole)
        svLog = findViewById(R.id.svLog)
        rgMode = findViewById(R.id.rgMode)
        spCrc = findViewById(R.id.spCrc)
        spEol = findViewById(R.id.spEol)
        etPayload = findViewById(R.id.etPayload)
        tvPreview = findViewById(R.id.tvPreview)
        etPollMs = findViewById(R.id.etPollMs)
        cbMacroSeq = findViewById(R.id.cbMacroSeq)
        btnPollToggle = findViewById(R.id.btnPollToggle)
        tvPollCount = findViewById(R.id.tvPollCount)
        tvDecoder = findViewById(R.id.tvDecoder)

        btnConnect.setOnClickListener {
            if (isConnected()) {
                disconnectAll()
            } else {
                if (isBluetoothMode()) {
                    connectBluetoothDevice()
                } else {
                    requestAndConnectUsb()
                }
            }
        }

        btnRefreshBt.setOnClickListener {
            checkBtPermissionAndRefresh()
        }

        findViewById<Button>(R.id.btnLoadJson).setOnClickListener {
            openJsonLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
        }

        findViewById<Button>(R.id.btnSaveJson).setOnClickListener {
            val ts = SimpleDateFormat("yyyyMMdd_HHmm", Locale.getDefault()).format(Date())
            saveJsonLauncher.launch("ppa_slots_$ts.json")
        }

        findViewById<Button>(R.id.btnSampleRx).setOnClickListener {
            val sample = "PW  1\u000200  8528  8679  C  10 10 10   0.00  23.53   53   4.8 /////\u0003\r\n"
            val bytes = sample.toByteArray(Charsets.ISO_8859_1)
            appendLog("RX", bytes)
            tvDecoder.text = ProtocolEngine.analyzePacket("RX", bytes)
        }
        findViewById<Button>(R.id.btnClearLog).setOnClickListener {
            tvLogConsole.text = ""
        }
        findViewById<Button>(R.id.btnSend).setOnClickListener {
            sendMainPayload()
        }
        btnPollToggle.setOnClickListener {
            if (isPolling) stopPolling() else startPolling()
        }
        findViewById<Button>(R.id.btnAbout).setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("프로그램 정보 (About)")
                .setMessage("PC Protocol Analyzer (Android USB OTG & Bluetooth SPP)\nVersion 1.2.2 (HC-05 RFCOMM Fallback)\n\n개발자: 이주호\n소속: 웨더링크 (Weatherlink)")
                .setPositiveButton("확인", null)
                .show()
        }

        etPayload.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { updatePreview() }
            override fun afterTextChanged(s: Editable?) {}
        })
        rgMode.setOnCheckedChangeListener { _, _ -> updatePreview() }
    }

    private fun getFileNameFromUri(uri: Uri): String {
        var result: String? = null
        if (uri.scheme == "content") {
            contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) result = cursor.getString(idx)
                }
            }
        }
        if (result == null) {
            result = uri.path
            val cut = result?.lastIndexOf('/') ?: -1
            if (cut != -1 && result != null) {
                result = result!!.substring(cut + 1)
            }
        }
        return result ?: "unknown.json"
    }

    private fun loadSlotsFromJsonUri(uri: Uri) {
        try {
            val fileName = getFileNameFromUri(uri)
            val jsonText = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                ?: throw IOException("파일을 열 수 없습니다.")

            val arr = JSONArray(jsonText.trim())
            val count = minOf(arr.length(), slots.size)
            for (i in 0 until count) {
                val obj = arr.getJSONObject(i)
                val chk = obj.optBoolean("chk", obj.optBoolean("checked", false))
                val name = obj.optString("name", "슬롯${i + 1}")
                val mode = obj.optString("mode", "ASCII").uppercase(Locale.getDefault())
                val cmd = obj.optString("cmd", obj.optString("command", ""))
                val crc = obj.optString("crc", "None")
                val eol = obj.optString("eol", "None")

                slots[i] = MacroSlot(
                    checked = chk,
                    name = name,
                    mode = if (mode == "HEX") "HEX" else "ASCII",
                    command = cmd,
                    crc = crc,
                    eol = eol
                )
            }
            for (i in count until slots.size) {
                slots[i] = MacroSlot(false, "예비${i + 1}", "ASCII", "", "None", "None")
            }

            if (isPolling) stopPolling()
            setupMacroSlotViews()
            appendLog("SYS", "JSON 불러오기 완료: $fileName (${count}개 슬롯 적용)".toByteArray())
            Toast.makeText(this, "$fileName 불러오기 완료", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            appendLog("SYS", "JSON 불러오기 실패: ${e.message}".toByteArray())
            Toast.makeText(this, "JSON 형식 오류: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun saveSlotsToJsonUri(uri: Uri) {
        try {
            val arr = JSONArray()
            for (s in slots) {
                val obj = JSONObject().apply {
                    put("chk", s.checked)
                    put("name", s.name)
                    put("mode", s.mode)
                    put("cmd", s.command)
                    put("crc", s.crc)
                    put("eol", s.eol)
                }
                arr.put(obj)
            }
            contentResolver.openOutputStream(uri)?.bufferedWriter(Charsets.UTF_8)?.use { writer ->
                writer.write(arr.toString(2))
            } ?: throw IOException("파일 쓰기 스트림을 열 수 없습니다.")

            val fileName = getFileNameFromUri(uri)
            appendLog("SYS", "JSON 저장 완료: $fileName".toByteArray())
            Toast.makeText(this, "$fileName 저장 완료", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            appendLog("SYS", "JSON 저장 실패: ${e.message}".toByteArray())
            Toast.makeText(this, "저장 실패: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun setupSpinners() {
        val connTypes = listOf("USB OTG", "Bluetooth (SPP)")
        spConnType.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, connTypes)
        spConnType.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (isConnected()) disconnectAll()
                if (position == 1) {
                    llUsbControls.visibility = View.GONE
                    llBtControls.visibility = View.VISIBLE
                    btnConnect.text = "BT 연결"
                    checkBtPermissionAndRefresh()
                } else {
                    llBtControls.visibility = View.GONE
                    llUsbControls.visibility = View.VISIBLE
                    btnConnect.text = "USB 연결"
                }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        val bauds = listOf("1200", "2400", "4800", "9600", "19200", "38400", "57600", "115200")
        spBaud.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, bauds)
        spBaud.setSelection(3)

        spDataBits.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, listOf("8", "7"))
        spParity.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, listOf("None", "Even", "Odd"))
        spStopBits.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, listOf("1", "2"))

        val crcs = listOf("None", "CRC-16 (Modbus LE)", "CRC-16 (Modbus BE)", "Checksum-8 (Sum)", "XOR-8")
        spCrc.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, crcs)

        val eols = listOf("None", "CR (0D)", "LF (0A)", "CRLF (0D0A)")
        spEol.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, eols)
        spEol.setSelection(3)

        val listener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) = updatePreview()
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        spCrc.onItemSelectedListener = listener
        spEol.onItemSelectedListener = listener
    }

    private fun checkBtPermissionAndRefresh() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val needed = mutableListOf<String>()
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.BLUETOOTH_CONNECT)
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.BLUETOOTH_SCAN)
            }
            if (needed.isNotEmpty()) {
                btPermissionLauncher.launch(needed.toTypedArray())
                return
            }
        }
        refreshPairedBluetoothDevices()
    }

    @SuppressLint("MissingPermission")
    private fun refreshPairedBluetoothDevices() {
        val adapter = bluetoothAdapter
        if (adapter == null) {
            appendLog("SYS", "이 기기는 블루투스를 지원하지 않습니다.".toByteArray())
            return
        }
        if (!adapter.isEnabled) {
            appendLog("SYS", "스마트폰의 블루투스가 꺼져 있습니다. 먼저 블루투스를 켜주세요.".toByteArray())
            spBtDevice.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, listOf("(블루투스 꺼짐)"))
            pairedDevicesList.clear()
            return
        }

        val bonded = adapter.bondedDevices
        pairedDevicesList.clear()
        val labels = mutableListOf<String>()
        if (bonded.isNullOrEmpty()) {
            labels.add("(페어링된 기기 없음)")
            appendLog("SYS", "페어링된 블루투스 기기가 없습니다. 안드로이드 [설정 > 블루투스]에서 먼저 기기를 등록(PIN: 1234 또는 0000)하세요.".toByteArray())
        } else {
            for (dev in bonded) {
                pairedDevicesList.add(dev)
                val name = dev.name ?: "Unknown"
                labels.add("$name (${dev.address})")
            }
            appendLog("SYS", "페어링된 블루투스 기기 ${pairedDevicesList.size}개 로드 완료".toByteArray())
        }
        spBtDevice.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, labels)
    }

    @SuppressLint("MissingPermission")
    private fun connectBluetoothDevice() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            checkBtPermissionAndRefresh()
            return
        }
        val idx = spBtDevice.selectedItemPosition
        if (pairedDevicesList.isEmpty() || idx < 0 || idx >= pairedDevicesList.size) {
            appendLog("SYS", "연결할 블루투스 기기를 선택하세요. (안드로이드 블루투스 설정에서 먼저 페어링 필요)".toByteArray())
            return
        }
        val device = pairedDevicesList[idx]
        val devName = device.name ?: device.address

        btnConnect.isEnabled = false
        btnConnect.text = "연결 중..."
        appendLog("SYS", "블루투스 SPP 연결 시도 중: $devName ...".toByteArray())

        Thread {
            try {
                try { bluetoothAdapter?.cancelDiscovery() } catch (_: Exception) {}

                var connectedSocket: BluetoothSocket? = null
                var lastError: Exception? = null

                // 1차 시도: 표준 Secure SPP 소켓
                try {
                    val s1 = device.createRfcommSocketToServiceRecord(SPP_UUID)
                    s1.connect()
                    connectedSocket = s1
                } catch (e1: Exception) {
                    lastError = e1
                    // 2차 시도: Insecure SPP 소켓 (일부 HC-05 PIN 미인증/레거시 펌웨어용)
                    try {
                        val s2 = device.createInsecureRfcommSocketToServiceRecord(SPP_UUID)
                        s2.connect()
                        connectedSocket = s2
                    } catch (e2: Exception) {
                        lastError = e2
                        // 3차 시도: Reflection을 통한 RFCOMM Channel 1 직접 연결 (HC-05/HPS-120 호환 우회 방식)
                        try {
                            val method = device.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
                            val s3 = method.invoke(device, 1) as BluetoothSocket
                            s3.connect()
                            connectedSocket = s3
                        } catch (e3: Exception) {
                            lastError = e3
                        }
                    }
                }

                val socket = connectedSocket ?: throw (lastError ?: IOException("SPP 소켓 연결 실패"))
                btSocket = socket
                btInputStream = socket.inputStream
                btOutputStream = socket.outputStream
                isBtConnected = true

                handler.post {
                    btnConnect.isEnabled = true
                    btnConnect.text = "연결 해제"
                    tvStatus.text = "● BT 연결됨 ($devName)"
                    tvStatus.setTextColor(0xFF34D399.toInt())
                    appendLog("SYS", "블루투스 시리얼 연결 성공: $devName".toByteArray())
                }
                startBluetoothReadLoop()
            } catch (e: Exception) {
                handler.post {
                    btnConnect.isEnabled = true
                    btnConnect.text = "BT 연결"
                    appendLog("SYS", "블루투스 연결 실패 (${e.message}). 기기 전원 또는 BLE 전용 여부를 확인하세요.".toByteArray())
                    disconnectAll()
                }
            }
        }.start()
    }

    private fun startBluetoothReadLoop() {
        btReadThread = Thread {
            val buffer = ByteArray(1024)
            while (isBtConnected) {
                try {
                    val stream = btInputStream ?: break
                    val bytesRead = stream.read(buffer)
                    if (bytesRead > 0) {
                        val packet = buffer.copyOf(bytesRead)
                        handler.post {
                            appendLog("RX", packet)
                            tvDecoder.text = ProtocolEngine.analyzePacket("RX", packet)
                        }
                    } else if (bytesRead == -1) {
                        throw IOException("원격 블루투스 기기에서 연결을 종료했습니다.")
                    }
                } catch (e: Exception) {
                    if (isBtConnected) {
                        handler.post {
                            appendLog("SYS", "블루투스 수신 종료: ${e.message}".toByteArray())
                            disconnectAll()
                        }
                    }
                    break
                }
            }
        }.apply { start() }
    }

    private fun setupTokenButtons() {
        val container = findViewById<LinearLayout>(R.id.llTokenButtons)
        val tokens = listOf("{STX}", "{ETX}", "{ENQ}", "{ACK}", "{NAK}", "{ESC}", "{HT}", "{CR}", "{LF}")
        for (tok in tokens) {
            val btn = Button(this).apply {
                text = tok
                textSize = 11f
                setOnClickListener {
                    rgMode.check(R.id.rbAscii)
                    val pos = etPayload.selectionStart.coerceAtLeast(0)
                    etPayload.text.insert(pos, tok)
                }
            }
            container.addView(btn)
        }
    }

    private fun setupMacroSlotViews() {
        val container = findViewById<LinearLayout>(R.id.llSlotsContainer)
        container.removeAllViews()
        slots.forEachIndexed { idx, slot ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }
            val cb = CheckBox(this).apply {
                isChecked = slot.checked
                setOnCheckedChangeListener { _, isChecked -> slot.checked = isChecked }
            }
            val tvName = TextView(this).apply {
                text = slot.name
                textSize = 11f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(150, LinearLayout.LayoutParams.WRAP_CONTENT)
                setOnClickListener { showSlotEditDialog(idx) }
            }
            val etCmd = EditText(this).apply {
                setText(slot.command)
                hint = "${slot.mode} / ${slot.eol}"
                textSize = 11.5f
                typeface = Typeface.MONOSPACE
                isSingleLine = true
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
                    override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) { slot.command = s?.toString() ?: "" }
                    override fun afterTextChanged(s: Editable?) {}
                })
            }
            val btnRun = Button(this).apply {
                text = "전송"
                textSize = 11f
                setOnClickListener { sendSlot(idx) }
            }
            row.addView(cb)
            row.addView(tvName)
            row.addView(etCmd)
            row.addView(btnRun)
            container.addView(row)
        }
    }

    private fun showSlotEditDialog(idx: Int) {
        val s = slots[idx]
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 20, 40, 10)
        }
        val etName = EditText(this).apply { setText(s.name); hint = "슬롯 이름" }
        val spModeDlg = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, listOf("ASCII", "HEX"))
            setSelection(if (s.mode == "HEX") 1 else 0)
        }
        val crcItems = listOf("None", "CRC-16 (Modbus LE)", "CRC-16 (Modbus BE)", "Checksum-8 (Sum)", "XOR-8")
        val spCrcDlg = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, crcItems)
            setSelection(crcItems.indexOf(s.crc).coerceAtLeast(0))
        }
        val eolItems = listOf("None", "CR (0D)", "LF (0A)", "CRLF (0D0A)")
        val spEolDlg = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, eolItems)
            setSelection(eolItems.indexOf(s.eol).coerceAtLeast(0))
        }

        layout.addView(TextView(this).apply { text = "슬롯 이름" })
        layout.addView(etName)
        layout.addView(TextView(this).apply { text = "전송 모드 (ASCII / HEX)" })
        layout.addView(spModeDlg)
        layout.addView(TextView(this).apply { text = "CRC / 체크섬" })
        layout.addView(spCrcDlg)
        layout.addView(TextView(this).apply { text = "종료 문자 (EOL)" })
        layout.addView(spEolDlg)

        AlertDialog.Builder(this)
            .setTitle("슬롯 #${idx + 1} 상세 설정")
            .setView(layout)
            .setPositiveButton("적용") { _, _ ->
                s.name = etName.text.toString().ifBlank { "슬롯${idx + 1}" }
                s.mode = spModeDlg.selectedItem.toString()
                s.crc = spCrcDlg.selectedItem.toString()
                s.eol = spEolDlg.selectedItem.toString()
                setupMacroSlotViews()
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun registerUsbReceiver() {
        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(usbReceiver, filter)
        }
    }

    private fun requestAndConnectUsb() {
        val drivers = UsbSerialProber.getDefaultProber().findAllDrivers(usbManager)
        if (drivers.isEmpty()) {
            appendLog("SYS", "연결된 USB 시리얼 장치가 없습니다. OTG 케이블을 확인하세요.".toByteArray())
            return
        }
        val driver = drivers[0]
        if (!usbManager.hasPermission(driver.device)) {
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val pi = PendingIntent.getBroadcast(this, 0, Intent(ACTION_USB_PERMISSION), flags)
            usbManager.requestPermission(driver.device, pi)
        } else {
            openUsbDevice(driver.device)
        }
    }

    private fun openUsbDevice(device: UsbDevice) {
        val drivers = UsbSerialProber.getDefaultProber().findAllDrivers(usbManager)
        val driver = drivers.firstOrNull { it.device.deviceId == device.deviceId } ?: return
        val connection = usbManager.openDevice(driver.device) ?: run {
            appendLog("SYS", "USB 장치 열기 실패".toByteArray())
            return
        }
        try {
            val port = driver.ports[0]
            port.open(connection)
            val baud = spBaud.selectedItem.toString().toInt()
            val dataBits = spDataBits.selectedItem.toString().toInt()
            val stopBits = if (spStopBits.selectedItem.toString() == "2") UsbSerialPort.STOPBITS_2 else UsbSerialPort.STOPBITS_1
            val parity = when (spParity.selectedItem.toString()) {
                "Even" -> UsbSerialPort.PARITY_EVEN
                "Odd" -> UsbSerialPort.PARITY_ODD
                else -> UsbSerialPort.PARITY_NONE
            }
            port.setParameters(baud, dataBits, stopBits, parity)
            serialPort = port

            ioManager = SerialInputOutputManager(port, this).also {
                Executors.newSingleThreadExecutor().submit(it)
            }

            tvStatus.text = "● USB 연결됨 ($baud)"
            tvStatus.setTextColor(0xFF34D399.toInt())
            btnConnect.text = "연결 해제"
            appendLog("SYS", "USB 시리얼 연결 성공 ($baud bps)".toByteArray())
        } catch (e: Exception) {
            appendLog("SYS", "포트 설정 오류: ${e.message}".toByteArray())
            disconnectAll()
        }
    }

    private fun disconnectAll() {
        stopPolling()

        try { ioManager?.stop() } catch (_: Exception) {}
        ioManager = null
        try { serialPort?.close() } catch (_: Exception) {}
        serialPort = null

        isBtConnected = false
        try { btInputStream?.close() } catch (_: Exception) {}
        btInputStream = null
        try { btOutputStream?.close() } catch (_: Exception) {}
        btOutputStream = null
        try { btSocket?.close() } catch (_: Exception) {}
        btSocket = null
        btReadThread = null

        tvStatus.text = "● 연결 끊김"
        tvStatus.setTextColor(0xFFF87171.toInt())
        btnConnect.isEnabled = true
        btnConnect.text = if (isBluetoothMode()) "BT 연결" else "USB 연결"
    }

    private fun updatePreview() {
        try {
            val mode = if (rgMode.checkedRadioButtonId == R.id.rbHex) "HEX" else "ASCII"
            val frame = ProtocolEngine.buildFrame(
                mode,
                etPayload.text.toString(),
                spCrc.selectedItem?.toString() ?: "None",
                spEol.selectedItem?.toString() ?: "None"
            )
            tvPreview.text = if (frame.isEmpty()) "미리보기: (데이터 없음)"
            else "미리보기: ${ProtocolEngine.toHexString(frame)} (${frame.size}B)"
        } catch (e: Exception) {
            tvPreview.text = "오류: ${e.message}"
        }
    }

    private fun writeBytes(frame: ByteArray) {
        if (frame.isEmpty()) return

        val port = serialPort
        if (port != null) {
            try {
                port.write(frame, 1000)
            } catch (e: Exception) {
                appendLog("SYS", "USB TX 오류: ${e.message}".toByteArray())
                stopPolling()
                return
            }
        }

        if (isBtConnected) {
            val out = btOutputStream
            if (out != null) {
                try {
                    out.write(frame)
                    out.flush()
                } catch (e: Exception) {
                    appendLog("SYS", "BT TX 오류: ${e.message}".toByteArray())
                    stopPolling()
                    disconnectAll()
                    return
                }
            }
        }

        appendLog("TX", frame)
        tvDecoder.text = ProtocolEngine.analyzePacket("TX", frame)
    }

    private fun sendMainPayload() {
        try {
            val mode = if (rgMode.checkedRadioButtonId == R.id.rbHex) "HEX" else "ASCII"
            val frame = ProtocolEngine.buildFrame(
                mode,
                etPayload.text.toString(),
                spCrc.selectedItem.toString(),
                spEol.selectedItem.toString()
            )
            writeBytes(frame)
        } catch (e: Exception) {
            appendLog("SYS", "패킷 생성 오류: ${e.message}".toByteArray())
        }
    }

    private fun sendSlot(idx: Int) {
        val s = slots[idx]
        try {
            val frame = ProtocolEngine.buildFrame(s.mode, s.command, s.crc, s.eol)
            if (frame.isNotEmpty()) writeBytes(frame)
        } catch (e: Exception) {
            appendLog("SYS", "[${s.name}] 오류: ${e.message}".toByteArray())
        }
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!isPolling) return
            if (cbMacroSeq.isChecked) {
                val active = slots.mapIndexedNotNull { i, s -> if (s.checked && s.command.isNotBlank()) i else null }
                if (active.isEmpty()) {
                    appendLog("SYS", "순차 폴링할 슬롯을 체크하세요.".toByteArray())
                    stopPolling()
                    return
                }
                sendSlot(active[macroCursor % active.size])
                macroCursor++
            } else {
                sendMainPayload()
            }
            pollCounter++
            tvPollCount.text = "${pollCounter}회"
            val interval = (etPollMs.text.toString().toLongOrNull() ?: 1000L).coerceAtLeast(50L)
            handler.postDelayed(this, interval)
        }
    }

    private fun startPolling() {
        isPolling = true
        pollCounter = 0
        macroCursor = 0
        btnPollToggle.text = "■ 중지"
        handler.post(pollRunnable)
    }

    private fun stopPolling() {
        isPolling = false
        handler.removeCallbacks(pollRunnable)
        btnPollToggle.text = "▶ 폴링 시작"
    }

    override fun onNewData(data: ByteArray) {
        handler.post {
            appendLog("RX", data)
            tvDecoder.text = ProtocolEngine.analyzePacket("RX", data)
        }
    }

    override fun onRunError(e: Exception) {
        handler.post {
            appendLog("SYS", "USB 수신 스레드 오류: ${e.message}".toByteArray())
            disconnectAll()
        }
    }

    private fun appendLog(dir: String, data: ByteArray) {
        val ts = SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault()).format(Date())
        val line = if (dir == "SYS") {
            "[$ts] [SYS] ${String(data, Charsets.UTF_8)}\n"
        } else {
            "[$ts] [$dir] (${data.size}B) HEX:${ProtocolEngine.toHexString(data)} | ASC:${ProtocolEngine.toReadableAscii(data)}\n"
        }
        tvLogConsole.append(line)
        svLog.post { svLog.fullScroll(View.FOCUS_DOWN) }
    }

    override fun onDestroy() {
        super.onDestroy()
        disconnectAll()
        try { unregisterReceiver(usbReceiver) } catch (_: Exception) {}
    }
}
