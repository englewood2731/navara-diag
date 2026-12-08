package com.example.transport

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothSocket
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.BufferedInputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import kotlin.math.roundToInt
import kotlin.math.sin

interface ElmTransport {
    val uri: String
    val label: String
    val isConnected: Boolean
    val isLiveTransport: Boolean get() = !uri.startsWith("replay://")
    suspend fun connect()
    suspend fun disconnect()
    suspend fun sendCommand(command: String, timeoutMs: Long = 3000L): String
}

/**
 * Offline Replay Simulator seeded with verified 2017 Nissan Navara D23 (YS23 / SID309 / X60B)
 * hex captures, multi-frame 23-byte ISO-TP 22255A-2225A2 regen history fixtures,
 * N_H60A_4WD P181B DTC fixture, and stateful writable memory for offline testing.
 */
class ReplayTransport(
    override val uri: String = "replay://default",
    private val enableDynamicDrift: Boolean = true
) : ElmTransport {

    override val label: String = "Offline Replay (D23 SID309)"
    override val isLiveTransport: Boolean = false

    @Volatile
    override var isConnected: Boolean = false
        private set

    @Volatile
    var simulateActiveRegen: Boolean = false

    @Volatile
    var deterministicFixtureMode: Boolean = false

    private var activeTxHeader: String = "7E0"
    private var tickCounter: Int = 0

    // Mutable ECU DID store allowing armed 2E / 3B writes & rollback verification in Replay mode
    private val sid309WritableDids = mutableMapOf(
        "2432" to "23AA", // CSF upstream temperature setpoint (640.0 °C)
        "24FB" to "8004", // Diff pressure adaptation offset (+4 hPa)
        "24C2" to "8003", // Diff pressure adaptation offset 24C2 (+3 mbar)
        "211B" to "0704", // Oil dilution rate (2.74%)
        "242C" to "0220", // DPF Soot mass (5.44 g)
        "2558" to "0156", // Distance since last regen (342 km)
        "2701" to "414231324344", // Replay fixture injector 1 code "AB12CD"
        "2702" to "454633344748", // Replay fixture injector 2 code "EF34GH"
        "2703" to "4A4B35364C4D", // Replay fixture injector 3 code "JK56LM"
        "2704" to "4E5037385152", // Replay fixture injector 4 code "NP78QR"
        "F190" to "4D4E5443424E4432334130303132333435" // Sample Navara D23 VIN
    )

    // Module DTC memory keyed by CAN TX header
    private val moduleDtcs = mutableMapOf(
        "7E0" to mutableListOf<String>(), // SID309 clean
        "746" to mutableListOf("181B0009"), // N_H60A_4WD (1E): P181B (testFailed + confirmed, MIL off)
        "740" to mutableListOf("50350008"), // ABS-VDC (01): C1035 stored
        "75B" to mutableListOf<String>(), // DIFF_LOCK (1B)
        "745" to mutableListOf("95600008"), // BCM (26): B1560 stored
        "74D" to mutableListOf<String>(), // USM (27)
        "744" to mutableListOf<String>(), // HVAC (29)
        "752" to mutableListOf<String>(), // AB-SRS (2C)
        "743" to mutableListOf<String>(), // METER (51)
        "7E1" to mutableListOf<String>()  // TCM (6E)
    )

    override suspend fun connect() {
        isConnected = true
        activeTxHeader = "7E0"
    }

    override suspend fun disconnect() {
        isConnected = false
    }

    fun readRawDidHex(did: String): String? = sid309WritableDids[did.uppercase()]

    override suspend fun sendCommand(command: String, timeoutMs: Long): String {
        if (!isConnected) throw ElmTransportException("ReplayTransport is disconnected")
        val cmd = SafetyGate.normalize(command)

        if (cmd.startsWith("AT")) {
            return handleAtCommand(cmd)
        }

        return when (activeTxHeader) {
            "7E0" -> handleSid309(cmd)
            else -> handleSecondaryModule(activeTxHeader, cmd)
        }
    }

    private fun handleAtCommand(cmd: String): String = when {
        cmd == "ATZ" || cmd == "ATI" -> "ELM327 v1.5 (Veepeak BLE+ Replay)\r\r>"
        cmd == "ATRV" -> "14.1V\r\r>"
        cmd == "ATDP" -> "ISO 15765-4 (CAN 11/500)\r\r>"
        cmd == "ATDPN" -> "A6\r\r>"
        cmd.startsWith("ATSH") -> {
            activeTxHeader = cmd.removePrefix("ATSH").padStart(3, '0')
            "OK\r\r>"
        }
        else -> "OK\r\r>"
    }

    private fun handleSid309(cmd: String): String {
        tickCounter++
        val wave = if (enableDynamicDrift && !deterministicFixtureMode) sin(tickCounter * 0.25) else 0.0

        if (cmd.startsWith("10")) {
            val sub = cmd.drop(2).take(2).ifEmpty { "01" }
            return "50${sub}003201F4\r\r>"
        }
        if (cmd.startsWith("3E")) return "7E00\r\r>"
        if (cmd.startsWith("11")) return "5101\r\r>"
        if (cmd.startsWith("27")) return "67${cmd.drop(2).take(2)}A1B2C3D4\r\r>"

        if (cmd.startsWith("14")) {
            moduleDtcs["7E0"]?.clear()
            return "54\r\r>"
        }

        if (cmd.startsWith("1902")) {
            val dtcs = moduleDtcs["7E0"].orEmpty().joinToString("")
            return "590209$dtcs\r\r>"
        }

        if (cmd.startsWith("31")) {
            val sub = cmd.drop(2).take(2)
            val rid = cmd.drop(4).take(4)
            if (rid == "0402") {
                sid309WritableDids["24FB"] = "8000"
                sid309WritableDids["24C2"] = "8000"
            }
            if (rid == "0205") {
                sid309WritableDids["211B"] = "0000"
            }
            if (rid == "0301") {
                sid309WritableDids["242C"] = "0000"
            }
            return "71$sub${rid}00\r\r>"
        }

        if (cmd.startsWith("2E") && cmd.length >= 8) {
            val did = cmd.substring(2, 6)
            val valueHex = cmd.substring(6)
            sid309WritableDids[did] = valueHex
            return "6E$did\r\r>"
        }

        if (cmd.startsWith("3B") && cmd.length >= 6) {
            val lid = cmd.substring(2, 4)
            return "7B$lid\r\r>"
        }

        if (cmd == "010C") {
            val rpm = if (simulateActiveRegen) 2150 else (1820 + (wave * 180).roundToInt())
            val raw = rpm * 4
            return "410C%04X\r\r>".format(raw)
        }
        if (cmd == "010D") {
            val kmh = if (simulateActiveRegen) 92 else (78 + (wave * 8).roundToInt()).coerceAtLeast(0)
            return "410D%02X\r\r>".format(kmh)
        }
        if (cmd == "0105") {
            return "4105%02X\r\r>".format(88 + 40)
        }

        if (cmd.startsWith("22") && cmd.length == 6) {
            val did = cmd.substring(2, 6)
            return handleSid309Did(did, wave)
        }

        return "NO DATA\r\r>"
    }

    private fun handleSid309Did(did: String, wave: Double): String {
        when (did) {
            "255A" -> return formatMultiFrame(
                "62255A019A018101BA01680200018E01A9017801D40156"
            )
            "255B" -> return formatMultiFrame(
                "62255B010C00FE011000F9011D0105010E010001080102"
            )
            "255D" -> return formatMultiFrame(
                "62255D03AE039303C0037403BE039803A7037C03CB03B2"
            )
            // Start reasons (10 bytes, A..J => H09..H00): values 1=High Soot, 2=Regen Restart, 3=Speed Req, 4=DeSOx Need
            "25A2" -> return formatMultiFrame("6225A201020101030104010201")
            "255C" -> return formatMultiFrame("62255C01010102010101030101")
        }

        if (deterministicFixtureMode) {
            return when (did) {
                "2432" -> "622432${sid309WritableDids["2432"]}\r\r>"
                "2439" -> "6224390FA2\r\r>"
                "242C" -> "62242C${sid309WritableDids["242C"]}\r\r>"
                "211B" -> "62211B${sid309WritableDids["211B"]}\r\r>"
                "2056" -> if (simulateActiveRegen) "62205603\r\r>" else "62205601\r\r>" // 3 = DPF Regen, 1 = Regular
                "2542" -> "6225428016\r\r>"
                else -> lookupStandardSid309Did(did, 0.0)
            }
        }

        return lookupStandardSid309Did(did, wave)
    }

    private fun lookupStandardSid309Did(did: String, wave: Double): String {
        val regen = simulateActiveRegen

        return when (did) {
            "2432" -> "622432${sid309WritableDids["2432"] ?: "23AA"}\r\r>"
            "242C" -> {
                if (!regen && !enableDynamicDrift) "62242C${sid309WritableDids["242C"]}\r\r>"
                else {
                    val base = (sid309WritableDids["242C"]?.toIntOrNull(16) ?: 0x0220)
                    val sootRaw = if (regen) (2140 - (tickCounter % 180) * 4).coerceAtLeast(380)
                    else (base + (wave * 18).roundToInt()).coerceAtLeast(0)
                    "62242C%04X\r\r>".format(sootRaw)
                }
            }
            "254A" -> "62254A%04X\r\r>".format(if (regen) 2080 else 562)
            "242D" -> "62242D%04X\r\r>".format(if (regen) 2110 else 550)
            "242E" -> "62242E%04X\r\r>".format(if (regen) 1180 else 185)
            "2542" -> {
                val dp = if (regen) (68 + (wave * 12).roundToInt()) else (24 + (wave * 7).roundToInt())
                "622542%04X\r\r>".format(32768 + dp)
            }
            "2443" -> {
                val dp = if (regen) (66 + (wave * 11).roundToInt()) else (23 + (wave * 6).roundToInt())
                "622443%04X\r\r>".format(32768 + dp)
            }
            "2541" -> "622541%04X\r\r>".format(32768 + 31)
            "24FB" -> "6224FB${sid309WritableDids["24FB"] ?: "8004"}\r\r>"
            "24C2" -> "6224C2${sid309WritableDids["24C2"] ?: "8003"}\r\r>"
            "2444" -> "622444806A\r\r>"
            "FD27" -> "62FD271B90\r\r>"
            "2446" -> "6224460424\r\r>"
            "2439" -> {
                val tempX10 = if (regen) (5620 + (wave * 140).roundToInt()) else (0x0FA2 - 2730 + (wave * 85).roundToInt())
                "622439%04X\r\r>".format(2730 + tempX10)
            }
            "24F3" -> {
                val tempX10 = if (regen) (5980 + (wave * 120).roundToInt()) else (2480 + (wave * 70).roundToInt())
                "6224F3%04X\r\r>".format(2730 + tempX10)
            }
            "2442" -> {
                val tempX10 = if (regen) (6340 + (wave * 110).roundToInt()) else (2310 + (wave * 65).roundToInt())
                "622442%04X\r\r>".format(2730 + tempX10)
            }
            "2441" -> {
                val tempX10 = if (regen) (6120 + (wave * 95).roundToInt()) else (2140 + (wave * 55).roundToInt())
                "622441%04X\r\r>".format(2730 + tempX10)
            }
            // Verified SID309 Combustion Mode (222056 low nibble): 1 = Regular, 3 = DPF Regen
            "2056" -> "622056%02X\r\r>".format(if (regen) 0x03 else 0x01)
            "2053" -> "622053%02X\r\r>".format(if (regen) 0x03 else 0x01)
            "2124" -> "62212401\r\r>"
            "2127" -> "622127%02X\r\r>".format(if (regen) 0x01 else 0x00)
            "280D" -> {
                val postInj = if (regen) (1420 + (wave * 180).roundToInt()) else 0
                "62280D%04X\r\r>".format(postInj)
            }
            "2809" -> {
                val mainInj = if (regen) 2840 else (1960 + (wave * 240).roundToInt())
                "622809%04X\r\r>".format(mainInj)
            }
            "24FA" -> "6224FA%04X\r\r>".format(if (regen) 6820 else 4150)
            "2401" -> "622401%04X\r\r>".format(if (regen) 1820 else (1420 + (wave * 90).roundToInt()))
            "2412" -> "622412%04X\r\r>".format(6120)
            "2448" -> "622448%04X\r\r>".format(1680)
            "2001" -> {
                val ectX10 = if (regen) 915 else (878 + (wave * 12).roundToInt())
                "622001%04X\r\r>".format(2730 + ectX10)
            }
            "2558" -> "622558${sid309WritableDids["2558"] ?: "0156"}\r\r>"
            "2556" -> "622556%04X\r\r>".format(if (regen) 4120 else 0)
            "2559" -> "622559%04X\r\r>".format(if (regen) 640 else 946)
            "211B" -> "62211B${sid309WritableDids["211B"] ?: "0704"}\r\r>"
            "211E" -> "62211E00\r\r>"
            "3439" -> "62343912\r\r>"
            "2006" -> "622006021E24\r\r>"
            "25AD" -> "6225AD021CCE\r\r>"
            "2557" -> "622557042680\r\r>"
            "2487" -> "6224871D4C\r\r>"
            "2488" -> "6224886A40\r\r>"
            "2481" -> "6224819B\r\r>"
            "2482" -> "6224820018\r\r>"
            "2483" -> "6224830062\r\r>"
            "2484" -> "622484009E\r\r>"
            "2485" -> "62248500\r\r>"
            "255E" -> "62255E0003\r\r>"
            "25A3" -> "6225A30016\r\r>"
            "25A4" -> "6225A40002\r\r>"
            "25A5" -> "6225A50001\r\r>"
            "25A7" -> "6225A70013\r\r>"
            "24B2" -> "6224B269\r\r>"
            "24A5" -> "6224A500DC\r\r>"
            "24B1" -> "6224B100FA\r\r>"
            "24A6" -> "6224A60190\r\r>"
            "24A7" -> "6224A703E8\r\r>"
            "2434" -> "62243400\r\r>"
            "25AE" -> "6225AE01\r\r>"
            "25B5" -> "6225B501\r\r>"
            "2701", "2702", "2703", "2704", "F190" -> {
                "62$did${sid309WritableDids[did]}\r\r>"
            }
            else -> {
                val custom = sid309WritableDids[did]
                if (custom != null) "62$did$custom\r\r>" else "NO DATA\r\r>"
            }
        }
    }

    private fun handleSecondaryModule(header: String, cmd: String): String {
        if (!moduleDtcs.containsKey(header)) return "NO DATA\r\r>"
        if (cmd.startsWith("10")) return "50${cmd.drop(2).take(2)}003201F4\r\r>"
        if (cmd.startsWith("3E")) return "7E00\r\r>"
        if (cmd.startsWith("1902")) {
            val dtcs = moduleDtcs[header].orEmpty().joinToString("")
            return "590209$dtcs\r\r>"
        }
        if (cmd.startsWith("14")) {
            moduleDtcs[header]?.clear()
            return "54\r\r>"
        }
        if (cmd.startsWith("22F187") || cmd.startsWith("22F190") || cmd == "2180") {
            return "62F1873233373130344A4D3041\r\r>"
        }
        if (cmd.startsWith("31")) {
            return "71${cmd.drop(2).take(6)}00\r\r>"
        }
        if (cmd.startsWith("2E")) {
            return "6E${cmd.drop(2).take(4)}\r\r>"
        }
        return "NO DATA\r\r>"
    }

    private fun formatMultiFrame(payloadHex: String): String {
        val byteLen = payloadHex.length / 2
        val sb = StringBuilder()
        sb.append("%03X\r".format(byteLen))
        var pos = 0
        var seq = 0
        while (pos < payloadHex.length) {
            val chunkLen = if (seq == 0) 12 else 14
            val end = (pos + chunkLen).coerceAtMost(payloadHex.length)
            val chunk = payloadHex.substring(pos, end).padEnd(chunkLen, '0')
            sb.append("%X:%s\r".format(seq and 0x0F, chunk))
            pos = end
            seq++
        }
        sb.append("\r>")
        return sb.toString()
    }
}

/**
 * Standard TCP Bridge ELM327 transport (e.g. tcp://192.168.50.10:35000).
 */
class TcpTransport(
    val host: String,
    val port: Int = 35000
) : ElmTransport {

    override val uri: String = "tcp://$host:$port"
    override val label: String = "TCP Bridge ($host:$port)"
    override val isLiveTransport: Boolean = true

    private var socket: Socket? = null
    private var input: BufferedInputStream? = null
    private var output: OutputStream? = null

    @Volatile
    override var isConnected: Boolean = false
        private set

    override suspend fun connect() = withContext(Dispatchers.IO) {
        disconnect()
        try {
            val s = Socket()
            s.connect(InetSocketAddress(host, port), 4000)
            s.soTimeout = 3000
            socket = s
            input = BufferedInputStream(s.getInputStream())
            output = s.getOutputStream()
            isConnected = true
        } catch (e: Exception) {
            disconnect()
            throw ElmTransportException("TCP connect failed ($host:$port): ${e.message}", e)
        }
    }

    override suspend fun disconnect() = withContext(Dispatchers.IO) {
        isConnected = false
        runCatching { input?.close() }
        runCatching { output?.close() }
        runCatching { socket?.close() }
        input = null
        output = null
        socket = null
    }

    override suspend fun sendCommand(command: String, timeoutMs: Long): String =
        withContext(Dispatchers.IO) {
            val out = output ?: throw ElmTransportException("TCP transport not connected")
            val inp = input ?: throw ElmTransportException("TCP transport not connected")
            val sock = socket ?: throw ElmTransportException("TCP transport not connected")

            try {
                sock.soTimeout = timeoutMs.toInt().coerceAtLeast(500)
                while (inp.available() > 0) inp.read()

                val payload = "${command.trim()}\r".toByteArray(Charsets.US_ASCII)
                out.write(payload)
                out.flush()

                val sb = StringBuilder()
                val deadline = System.currentTimeMillis() + timeoutMs
                while (System.currentTimeMillis() < deadline) {
                    val b = inp.read()
                    if (b == -1) {
                        isConnected = false
                        throw ElmTransportException("TCP socket closed by peer")
                    }
                    val ch = b.toChar()
                    sb.append(ch)
                    if (ch == '>') break
                }
                sb.toString()
            } catch (e: ElmTransportException) {
                throw e
            } catch (e: Exception) {
                isConnected = false
                throw ElmTransportException("TCP I/O error: ${e.message}", e)
            }
        }
}

/**
 * Android Bluetooth Classic (RFCOMM / SPP) ELM327 transport using standard SPP UUID
 * `00001101-0000-1000-8000-00805F9B34FB` for paired OBD-II adapters (e.g. VEEPEAK).
 */
class BluetoothClassicTransport(
    private val context: Context,
    val deviceAddress: String,
    val deviceName: String = "VEEPEAK"
) : ElmTransport {

    override val uri: String = "bt://$deviceAddress"
    override val label: String = "BT Classic ($deviceName)"
    override val isLiveTransport: Boolean = true

    private val ioMutex = Mutex()
    private var btSocket: BluetoothSocket? = null
    private var input: BufferedInputStream? = null
    private var output: OutputStream? = null

    @Volatile
    override var isConnected: Boolean = false
        private set

    @SuppressLint("MissingPermission")
    override suspend fun connect() = withContext(Dispatchers.IO) {
        disconnect()
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            ?: throw ElmTransportException("Bluetooth service unavailable on this device")
        val adapter = manager.adapter
            ?: throw ElmTransportException("Bluetooth adapter unavailable")
        if (!adapter.isEnabled) {
            throw ElmTransportException("Bluetooth is turned off — enable Bluetooth first")
        }

        try {
            runCatching { adapter.cancelDiscovery() }
            val device = adapter.getRemoteDevice(deviceAddress)
            val sock = device.createRfcommSocketToServiceRecord(SPP_UUID)
            sock.connect()
            btSocket = sock
            input = BufferedInputStream(sock.inputStream)
            output = sock.outputStream
            isConnected = true
        } catch (e: Exception) {
            disconnect()
            throw ElmTransportException("BT Classic SPP connect failed ($deviceName): ${e.message}", e)
        }
    }

    override suspend fun disconnect() = withContext(Dispatchers.IO) {
        isConnected = false
        runCatching { input?.close() }
        runCatching { output?.close() }
        runCatching { btSocket?.close() }
        input = null
        output = null
        btSocket = null
    }

    override suspend fun sendCommand(command: String, timeoutMs: Long): String = ioMutex.withLock {
        withContext(Dispatchers.IO) {
            val out = output ?: throw ElmTransportException("BT Classic not connected")
            val inp = input ?: throw ElmTransportException("BT Classic not connected")
            if (!isConnected) throw ElmTransportException("BT Classic transport disconnected")

            try {
                // Flush stale buffer bytes before sending
                while (inp.available() > 0) inp.read()

                val payload = "${command.trim()}\r".toByteArray(Charsets.US_ASCII)
                out.write(payload)
                out.flush()

                val sb = StringBuilder()
                val deadline = System.currentTimeMillis() + timeoutMs
                while (System.currentTimeMillis() < deadline) {
                    val avail = inp.available()
                    if (avail > 0) {
                        val b = inp.read()
                        if (b == -1) {
                            isConnected = false
                            throw ElmTransportException("BT Classic RFCOMM stream closed")
                        }
                        val ch = b.toChar()
                        sb.append(ch)
                        if (ch == '>') break
                    } else {
                        delay(8L)
                    }
                }
                if (sb.isEmpty()) {
                    throw ElmTransportException("BT Classic timeout waiting for '>' on $command")
                }
                sb.toString()
            } catch (e: ElmTransportException) {
                throw e
            } catch (e: Exception) {
                isConnected = false
                throw ElmTransportException("BT Classic I/O error: ${e.message}", e)
            }
        }
    }

    companion object {
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    }
}

/**
 * Hardened Android BLE GATT ELM327 transport for Android 13–16 and Veepeak OBDCheck BLE+:
 * - Supports FFF0/FFF1/FFF2, alternate 18F0/2AF0/2AF1, FFE0/FFE1 (HM-10), and Vgate E7810A71.
 * - Requests MTU 247 after service discovery (falling back cleanly to MTU 23 if rejected).
 * - Chunks outgoing writes to (MTU - 3) bytes.
 * - Uses modern API 33+ writeCharacteristic / writeDescriptor overloads on Android 13+.
 */
class BleTransport(
    private val context: Context,
    val deviceAddress: String,
    val deviceName: String = "Veepeak BLE+"
) : ElmTransport {

    override val uri: String = "ble://$deviceAddress"
    override val label: String = "BLE ($deviceName)"
    override val isLiveTransport: Boolean = true

    private val ioMutex = Mutex()
    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private var notifyChar: BluetoothGattCharacteristic? = null

    @Volatile
    private var negotiatedMtu: Int = 23

    private var connectDeferred: CompletableDeferred<Unit>? = null
    private var responseDeferred: CompletableDeferred<String>? = null
    private var chunkWriteDeferred: CompletableDeferred<Unit>? = null
    private val rxBuffer = StringBuilder()

    @Volatile
    override var isConnected: Boolean = false
        private set

    private val gattCallback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                negotiatedMtu = 23
                g.discoverServices()
            } else {
                isConnected = false
                connectDeferred?.completeExceptionally(
                    ElmTransportException("BLE disconnected (status=$status)")
                )
                chunkWriteDeferred?.completeExceptionally(
                    ElmTransportException("BLE disconnected during write")
                )
                responseDeferred?.completeExceptionally(
                    ElmTransportException("BLE link dropped during command")
                )
            }
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                connectDeferred?.completeExceptionally(ElmTransportException("BLE service discovery failed"))
                return
            }

            val matchedService = g.services.firstOrNull { svc ->
                svc.uuid in KNOWN_SERVICE_UUIDS
            } ?: g.services.firstOrNull { svc ->
                svc.characteristics.any { c ->
                    (c.properties and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE)) != 0
                } && svc.characteristics.any { c ->
                    (c.properties and (BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0
                }
            }

            if (matchedService == null) {
                connectDeferred?.completeExceptionally(
                    ElmTransportException("No ELM327 UART GATT service found on $deviceName")
                )
                return
            }

            val chars = matchedService.characteristics
            notifyChar = chars.firstOrNull { it.uuid in KNOWN_NOTIFY_UUIDS }
                ?: chars.firstOrNull {
                    (it.properties and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE)) != 0
                }
            writeChar = chars.firstOrNull { it.uuid in KNOWN_WRITE_UUIDS }
                ?: chars.firstOrNull {
                    (it.properties and (BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0
                }

            val nc = notifyChar
            if (nc == null || writeChar == null) {
                connectDeferred?.completeExceptionally(
                    ElmTransportException("ELM327 GATT notify/write characteristics missing")
                )
                return
            }

            // Request MTU 247 after service discovery; fall back gracefully to 23 if rejected
            val mtuRequested = runCatching { g.requestMtu(TARGET_MTU) }.getOrDefault(false)
            if (!mtuRequested) {
                negotiatedMtu = 23
                enableNotifications(g, nc)
            }
        }

        @SuppressLint("MissingPermission")
        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            negotiatedMtu = if (status == BluetoothGatt.GATT_SUCCESS && mtu >= 23) mtu else 23
            val nc = notifyChar
            if (nc != null) {
                enableNotifications(g, nc)
            } else {
                connectDeferred?.completeExceptionally(
                    ElmTransportException("BLE notify characteristic unavailable after MTU negotiation")
                )
            }
        }

        override fun onDescriptorWrite(
            g: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                isConnected = true
                connectDeferred?.complete(Unit)
            } else {
                connectDeferred?.completeExceptionally(
                    ElmTransportException("BLE CCCD enable failed (status=$status)")
                )
            }
        }

        override fun onCharacteristicWrite(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                chunkWriteDeferred?.complete(Unit)
            } else {
                chunkWriteDeferred?.completeExceptionally(
                    ElmTransportException("BLE write callback error (status=$status)")
                )
            }
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            onNotifyBytes(value)
        }

        @Suppress("DEPRECATION")
        @Deprecated("Legacy API callback for Android < 13")
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            characteristic.value?.let { onNotifyBytes(it) }
        }
    }

    @SuppressLint("MissingPermission")
    private fun enableNotifications(g: BluetoothGatt, nc: BluetoothGattCharacteristic) {
        g.setCharacteristicNotification(nc, true)
        val cccd = nc.getDescriptor(CCCD_UUID)
        if (cccd == null) {
            isConnected = true
            connectDeferred?.complete(Unit)
            return
        }

        val enableVal = if ((nc.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) {
            BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        } else {
            BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val statusCode = g.writeDescriptor(cccd, enableVal)
            if (statusCode != BluetoothStatusCodes.SUCCESS) {
                connectDeferred?.completeExceptionally(
                    ElmTransportException("BLE API 33+ writeDescriptor failed (code=$statusCode)")
                )
            }
        } else {
            @Suppress("DEPRECATION")
            cccd.value = enableVal
            @Suppress("DEPRECATION")
            val ok = g.writeDescriptor(cccd)
            if (!ok) {
                connectDeferred?.completeExceptionally(
                    ElmTransportException("BLE legacy writeDescriptor failed")
                )
            }
        }
    }

    private fun onNotifyBytes(bytes: ByteArray) {
        val chunk = bytes.toString(Charsets.US_ASCII)
        synchronized(rxBuffer) {
            rxBuffer.append(chunk)
            if (rxBuffer.contains('>')) {
                val complete = rxBuffer.toString()
                rxBuffer.clear()
                responseDeferred?.complete(complete)
            }
        }
    }

    @SuppressLint("MissingPermission")
    override suspend fun connect() {
        disconnect()
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            ?: throw ElmTransportException("Bluetooth service unavailable on this device")
        val adapter = manager.adapter
            ?: throw ElmTransportException("Bluetooth adapter unavailable")
        if (!adapter.isEnabled) {
            throw ElmTransportException("Bluetooth is turned off — enable Bluetooth first")
        }
        val device = adapter.getRemoteDevice(deviceAddress)
        val deferred = CompletableDeferred<Unit>()
        connectDeferred = deferred
        gatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        withTimeout(12_000L) {
            deferred.await()
        }
    }

    @SuppressLint("MissingPermission")
    override suspend fun disconnect() {
        isConnected = false
        runCatching { gatt?.disconnect() }
        runCatching { gatt?.close() }
        gatt = null
        writeChar = null
        notifyChar = null
        negotiatedMtu = 23
    }

    @SuppressLint("MissingPermission")
    override suspend fun sendCommand(command: String, timeoutMs: Long): String = ioMutex.withLock {
        val g = gatt ?: throw ElmTransportException("BLE not connected")
        val wc = writeChar ?: throw ElmTransportException("BLE write characteristic missing")
        if (!isConnected) throw ElmTransportException("BLE transport disconnected")

        val deferred = CompletableDeferred<String>()
        synchronized(rxBuffer) {
            rxBuffer.clear()
            responseDeferred = deferred
        }

        val payload = "${command.trim()}\r".toByteArray(Charsets.US_ASCII)
        val maxChunkSize = (negotiatedMtu - 3).coerceAtLeast(20)
        val writeType = if ((wc.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        }

        var offset = 0
        while (offset < payload.size) {
            val end = (offset + maxChunkSize).coerceAtMost(payload.size)
            val chunk = payload.copyOfRange(offset, end)
            val writeAck = CompletableDeferred<Unit>()
            chunkWriteDeferred = writeAck

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val code = g.writeCharacteristic(wc, chunk, writeType)
                if (code != BluetoothStatusCodes.SUCCESS) {
                    throw ElmTransportException("BLE API 33+ writeCharacteristic failed (code=$code) for $command")
                }
            } else {
                @Suppress("DEPRECATION")
                wc.writeType = writeType
                @Suppress("DEPRECATION")
                wc.value = chunk
                @Suppress("DEPRECATION")
                val ok = g.writeCharacteristic(wc)
                if (!ok) {
                    throw ElmTransportException("BLE writeCharacteristic failed for $command")
                }
            }

            if (end < payload.size) {
                withTimeout(1500L) { writeAck.await() }
            }
            offset = end
        }

        withTimeout(timeoutMs) {
            deferred.await()
        }
    }

    companion object {
        private const val TARGET_MTU = 247
        private val CCCD_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        private val KNOWN_SERVICE_UUIDS = setOf(
            UUID.fromString("0000fff0-0000-1000-8000-00805f9b34fb"), // Veepeak OBDCheck BLE+ primary
            UUID.fromString("000018f0-0000-1000-8000-00805f9b34fb"), // Veepeak / alternate ELM327 BLE
            UUID.fromString("0000ffe0-0000-1000-8000-00805f9b34fb"), // HM-10 / generic ELM BLE
            UUID.fromString("e7810a71-73ae-499d-8c15-faa9aef0c3f2")  // Vgate / Nordic ELM BLE
        )
        private val KNOWN_NOTIFY_UUIDS = setOf(
            UUID.fromString("0000fff1-0000-1000-8000-00805f9b34fb"),
            UUID.fromString("00002af0-0000-1000-8000-00805f9b34fb"),
            UUID.fromString("0000ffe1-0000-1000-8000-00805f9b34fb"),
            UUID.fromString("bef8d6c9-9c21-4c9e-b632-bd58c1009f9f")
        )
        private val KNOWN_WRITE_UUIDS = setOf(
            UUID.fromString("0000fff2-0000-1000-8000-00805f9b34fb"),
            UUID.fromString("00002af1-0000-1000-8000-00805f9b34fb"),
            UUID.fromString("0000ffe1-0000-1000-8000-00805f9b34fb"),
            UUID.fromString("bef8d6c9-9c21-4c9e-b632-bd58c1009f9f")
        )
    }
}
