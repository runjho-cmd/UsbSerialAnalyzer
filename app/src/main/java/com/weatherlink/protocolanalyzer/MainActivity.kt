package com.weatherlink.protocolanalyzer

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import com.hoho.android.usbserial.util.SerialInputOutputManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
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
    }

    private lateinit var usbManager: UsbManager
    private var serialPort: UsbSerialPort? = null
    private var ioManager: SerialInputOutputManager? = null

    private lateinit var tvStatus: TextView
    private lateinit var btnConnect: Button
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
                    disconnectSerial()
                    appendLog("SYS", "USB 케이블이 분리되었습니다.".toByteArray())
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
        bindViews()
        setupSpinners()
        setupTokenButtons()
        setupMacroSlotViews()
        registerUsbReceiver()
        updatePreview()
        appendLog("SYS", "Android USB Serial 프로토콜 분석기 준비 완료 (개발: 이주호 / 웨더링크)".toByteArray())
    }

    private fun bindViews() {
        tvStatus = findViewById(R.id.tvStatus)
        btnConnect = findViewById(R.id.btnConnect)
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
            if (serialPort != null) disconnectSerial() else requestAndConnectUsb()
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
                .setMessage("PC Protocol Analyzer (Android USB OTG)\nVersion 1.0.0\n\n개발자: 이주호\n소속: 웨더링크 (Weatherlink)")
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

    private fun setupSpinners() {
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
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }
            val cb = CheckBox(this).apply {
                isChecked = slot.checked
                setOnCheckedChangeListener { _, isChecked -> slot.checked = isChecked }
            }
            val etCmd = EditText(this).apply {
                setText(slot.command)
                hint = slot.name
                textSize = 12f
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
            row.addView(etCmd)
            row.addView(btnRun)
            container.addView(row)
        }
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

            tvStatus.text = "● 연결됨 ($baud)"
            tvStatus.setTextColor(0xFF34D399.toInt())
            btnConnect.text = "연결 해제"
            appendLog("SYS", "USB 시리얼 연결 성공 ($baud bps)".toByteArray())
        } catch (e: Exception) {
            appendLog("SYS", "포트 설정 오류: ${e.message}".toByteArray())
            disconnectSerial()
        }
    }

    private fun disconnectSerial() {
        stopPolling()
        try { ioManager?.stop() } catch (_: Exception) {}
        ioManager = null
        try { serialPort?.close() } catch (_: Exception) {}
        serialPort = null

        tvStatus.text = "● 연결 끊김"
        tvStatus.setTextColor(0xFFF87171.toInt())
        btnConnect.text = "USB 연결"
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
                appendLog("SYS", "TX 오류: ${e.message}".toByteArray())
                stopPolling()
                return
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
            appendLog("SYS", "수신 스레드 오류: ${e.message}".toByteArray())
            disconnectSerial()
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
        disconnectSerial()
        try { unregisterReceiver(usbReceiver) } catch (_: Exception) {}
    }
}
