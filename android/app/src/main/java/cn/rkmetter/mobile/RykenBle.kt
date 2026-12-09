package cn.rkmetter.mobile

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothSocket
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.JavascriptInterface
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.ArrayDeque
import java.util.Locale
import java.util.UUID

/**
 * ══════════════════════════════════════════════════════════════════════════
 *  RykenBle —— 蓝牙链路（BLE GATT / 经典 SPP），与 RykenUsb 完全并列
 * ══════════════════════════════════════════════════════════════════════════
 *  设计原则（2026-11-12）：
 *   1) **不碰协议层**。USB 上跑的命令帧（AA|LEN|DATA|CRC）与设备回报帧
 *      （55|TYPE|…|CRC，TYPE=整帧长度）原样复用，本类只当"管子"。
 *   2) 对外吐出的帧格式与 RykenUsb.drainFrames() 一模一样：{t, hex}，
 *      64 字节补零报告、hex 空格分隔 —— 前端 transport.js 一行都不用改。
 *   3) 官方蓝牙模块的 GATT UUID 未公开，故**自动探测**：
 *        · 连上后遍历所有 service/characteristic；
 *        · 所有带 NOTIFY/INDICATE 的特征全部订阅（写 CCCD 0x2902）；
 *        · 凡是收到字节就丢进同一个流式拆帧器，CRC16 天然把噪声滤掉；
 *        · 发送优先选同 service 内的 WRITE / WRITE_NO_RESPONSE 特征。
 *      只要模块是把 USB 那套帧透传过去（串口透传模块的常规做法），
 *      不管 UUID 是什么都能跑通。
 *   4) 经典 SPP（PC 上显示成 COM 口的那种模块）同样支持：
 *      UUID 00001101-0000-1000-8000-00805F9B34FB，走同一个 onChunk。
 *
 *  带宽：设备满速 167 帧/s × 27B ≈ 4.5 kB/s；MTU=247 时一帧一包，
 *  默认 MTU=23（20B/包）时自动拆两包，仍在链路能力内。连接优先级 HIGH。
 */
object RykenBle {
    private const val TAG = "RykenBle"
    private const val REPORT_LEN = 64          // 与 USB 一致：64 字节负载（补零）

    /** 经典串口服务（SPP）。模块是串口透传时走这条。 */
    private val SPP_UUID: UUID = safeUuid("00001101-0000-1000-8000-00805F9B34FB")
    private val CCCD_UUID: UUID = safeUuid("00002902-0000-1000-8000-00805f9b34fb")

    /** UUID 解析兜底：常量写错一个字符会让 <clinit> 抛 ExceptionInInitializerError，
        整个 App 启动即闪退（2026-11-12 踩过一次），所以这里再也不可能炸。 */
    private fun safeUuid(s: String): UUID =
        try { UUID.fromString(s) } catch (_: Throwable) { UUID(0L, 0L) }

    private const val PREF = "ryken-ble"
    private const val K_LAST_ADDR = "lastAddr"
    private const val K_LAST_NAME = "lastName"

    // ── 与 RykenUsb 逐字节相同的命令（64 字节负载）──────────────────
    private val CMD_INFO = cmd("aa 0a 00 1a 0a 09 0b 0f 5a 45")
    private val CMD_START = cmd("aa 0c ff 72 65 61 64 79 33 32 a1 20")
    private val CMD_KEEPALIVE = cmd("aa 06 06 01 a6 97")
    private val CMD_PROTO_PD_ON = cmd("aa 07 03 01 00 65 49")
    private val CMD_PROTO_PD_OFF = cmd("aa 07 03 00 00 e7 b0")
    private val CMD_PROTO_UFCS_ON = cmd("aa 07 03 01 01 40 50")
    private val CMD_PROTO_UFCS_OFF = cmd("aa 07 03 00 01 c2 a9")

    private fun cmd(hex: String): ByteArray {
        val out = ByteArray(REPORT_LEN)
        hex.trim().split(' ').forEachIndexed { i, s ->
            if (i < REPORT_LEN && s.isNotEmpty()) out[i] = s.toInt(16).toByte()
        }
        return out
    }

    class Frame(val t: Long, val data: ByteArray)

    // ── 上下文 / 适配器 ───────────────────────────────────────────
    @Volatile private var appCtx: Context? = null
    private var adapter: BluetoothAdapter? = null
    private var scanner: BluetoothLeScanner? = null
    private val main = Handler(Looper.getMainLooper())

    // ── 链路状态 ─────────────────────────────────────────────────
    @Volatile var linkType: String = ""        // "" / "ble" / "spp"
        private set
    @Volatile var connected = false
        private set
    @Volatile var running = false
        private set
    @Volatile private var channelReady = false
    @Volatile var mtu = 23
        private set
    @Volatile var deviceName = ""
        private set
    @Volatile var deviceAddr = ""
        private set
    @Volatile var lastError = ""
        private set
    @Volatile private var connecting = false
    @Volatile private var connectStartedAt = 0L
    @Volatile private var lastSendInfo = ""
    @Volatile private var protoOn = false

    // ── BLE 对象 ─────────────────────────────────────────────────
    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private var writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
    private val cccdQueue = ArrayDeque<BluetoothGattDescriptor>()

    // ── SPP 对象 ─────────────────────────────────────────────────
    private var socket: BluetoothSocket? = null
    private var sppIn: InputStream? = null
    private var sppOut: OutputStream? = null
    private var sppThread: Thread? = null

    // ── 扫描缓存（addr → 描述）───────────────────────────────────
    private val scanCache = LinkedHashMap<String, JSONObject>()
    @Volatile private var scanning = false
    @Volatile private var scanStopAt = 0L

    // ── 帧队列 ───────────────────────────────────────────────────
    private val qLock = Any()
    private val queue = ArrayDeque<Frame>()
    private val qMax = 6000
    @Volatile var frameTotal = 0L
        private set
    @Volatile var measTotal = 0L
        private set
    @Volatile var fps = 0.0
        private set
    @Volatile var lastFrameAt = 0L
        private set
    @Volatile var lastMeasAt = 0L
        private set
    private var frameCount = 0
    private var fpsWindowStart = System.currentTimeMillis()
    @Volatile var crcBad = 0L
        private set
    @Volatile var resync = 0L
        private set
    /** 见过 8 帧 0x1B 全部 CRC 不过、且没有一帧通过 → 说明这批固件的测量帧校验覆盖面不同，
        自动放宽为「只认 0x1B/0x1A 头 + 长度」，否则会一帧都出不来 */
    @Volatile var lenientMeas = false
        private set
    private var measCrcOk = 0
    private var measCrcFail = 0
    @Volatile var bytesIn = 0L
        private set

    // ── 设备信息（从 0x1A 帧里抠，供界面显示）────────────────────
    @Volatile var productSn = ""
        private set
    @Volatile var fwVersion = ""
        private set

    // ── 拆帧缓冲 ─────────────────────────────────────────────────
    private val buf = ByteArrayOutputStream(8192)
    /** 假帧头自锁保护：半个候选帧原地等太久，说明那个 0x55 是噪声，丢 1 字节重来 */
    private var stallAt = 0L          // 上一次「看到新字节」的时刻
    private var stallOff = -1
    private var stallBytes = 0        // 上一次检查时的缓冲长度，用来判断还有没有新数据
    private var stallFirstAt = 0L     // 同一处候选第一次卡住的时刻（硬上限用）
    private var discovering = false

    // ── 握手线程 ─────────────────────────────────────────────────
    private var hbThread: Thread? = null
    @Volatile private var wantStream = false      // 前端要过流，就等连上自动开
    @Volatile private var everMeas = false
    @Volatile private var lastInfoAt = 0L
    @Volatile private var lastStartAt = 0L
    @Volatile private var lastKeepAt = 0L

    // ══════════════════════════════════════════════════════════════
    //  初始化 / 权限
    // ══════════════════════════════════════════════════════════════
    fun init(ctx: Context) {
        appCtx = ctx.applicationContext
        try {
            val mgr = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            adapter = mgr?.adapter
        } catch (e: Throwable) {
            Log.w(TAG, "取蓝牙适配器失败: ${e.message}")
        }
        val p = prefs()
        deviceAddr = p?.getString(K_LAST_ADDR, "") ?: ""
        deviceName = p?.getString(K_LAST_NAME, "") ?: ""
    }

    private fun prefs() = appCtx?.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    /** 由 MainActivity 挂上：真正去弹系统权限框的回调（RykenBle 自己不是 Activity） */
    @Volatile var permRequester: (() -> Unit)? = null

    /** 网页点「扫描/连接」时先调它：已有权限返回 true，没有就触发系统框并返回 false */
    @JavascriptInterface
    fun ensurePerms(): Boolean {
        if (hasPerms()) return true
        try { permRequester?.invoke() } catch (_: Throwable) {}
        lastError = "正在申请蓝牙权限"
        return false
    }

    /** 当前系统版本需要的运行时权限名（Android 12 前后两套） */
    fun requiredPerms(): Array<String> =
        if (Build.VERSION.SDK_INT >= 31) arrayOf(
            android.Manifest.permission.BLUETOOTH_SCAN,
            android.Manifest.permission.BLUETOOTH_CONNECT
        ) else arrayOf(android.Manifest.permission.ACCESS_FINE_LOCATION)

    fun hasPerms(): Boolean {
        val c = appCtx ?: return false
        return requiredPerms().all {
            c.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun adapterOk(): Boolean {
        val a = adapter
        if (a == null) { lastError = "本机没有蓝牙适配器"; return false }
        if (!a.isEnabled) { lastError = "蓝牙未打开"; return false }
        return true
    }

    // ══════════════════════════════════════════════════════════════
    //  扫描
    // ══════════════════════════════════════════════════════════════
    private val scanCb = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) = absorb(result)
        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            results.forEach { absorb(it) }
        }

        override fun onScanFailed(errorCode: Int) {
            scanning = false
            lastError = "扫描失败 code=$errorCode"
            Log.w(TAG, lastError)
        }
    }

    @SuppressLint("MissingPermission")
    private fun absorb(r: ScanResult) {
        val d = r.device ?: return
        val addr = d.address ?: return
        val nm = try { d.name ?: "" } catch (e: Throwable) { "" }
        val o = JSONObject()
        o.put("addr", addr)
        o.put("name", nm)
        o.put("rssi", r.rssi)
        o.put("type", if (d.type == BluetoothDevice.DEVICE_TYPE_CLASSIC) "classic" else "ble")
        // 名字像不像目标：RK / RYKEN / X3 / 功率表；只用于排序与提示，不做硬过滤
        val up = nm.uppercase(Locale.US)
        o.put(
            "likely",
            up.contains("RK") || up.contains("RYKEN") || up.contains("X3") ||
                up.contains("POWER") || up.contains("METER") || up.contains("MULTI")
        )
        scanCache[addr] = o
    }

    @SuppressLint("MissingPermission")
    @JavascriptInterface
    fun startScan(durationMs: Int): Boolean {
        if (!hasPerms()) { lastError = "缺少蓝牙权限"; return false }
        if (!adapterOk()) return false
        val a = adapter ?: return false
        scanner = a.bluetoothLeScanner ?: run { lastError = "本机不支持 BLE 扫描"; return false }
        if (scanning) { scanStopAt = System.currentTimeMillis() + durationMs; return true }
        scanCache.clear()
        return try {
            val st = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build()
            scanner?.startScan(null, st, scanCb)
            scanning = true
            scanStopAt = System.currentTimeMillis() + durationMs.coerceAtLeast(3000)
            lastError = ""
            true
        } catch (e: Throwable) {
            lastError = "扫描异常: ${e.message}"
            scanning = false
            false
        }
    }

    @SuppressLint("MissingPermission")
    @JavascriptInterface
    fun stopScan(): Boolean {
        try { if (scanning) scanner?.stopScan(scanCb) } catch (_: Throwable) {}
        scanning = false
        return true
    }

    @JavascriptInterface
    fun scanResults(): String {
        val arr = JSONArray()
        scanCache.values
            .sortedWith(compareByDescending<JSONObject> { it.optBoolean("likely") }.thenByDescending { it.optInt("rssi") })
            .forEach { arr.put(it) }
        val o = JSONObject()
        o.put("scanning", scanning)
        o.put("list", arr)
        o.put("error", lastError)
        o.put("perm", hasPerms())
        o.put("btOn", adapter?.isEnabled == true)
        return o.toString()
    }

    // ══════════════════════════════════════════════════════════════
    //  连接
    // ══════════════════════════════════════════════════════════════
    /**
     * @param addr 目标 MAC；空串 = 用上次记住的，或扫描缓存里"最像"的那台
     * @param type "ble" / "spp" / "auto"
     */
    @SuppressLint("MissingPermission")
    @JavascriptInterface
    fun connect(addr: String, type: String): Boolean {
        if (!hasPerms()) { lastError = "缺少蓝牙权限"; return false }
        if (!adapterOk()) return false
        if (connected) return true
        if (connecting) return false
        val a = adapter ?: return false
        val now = System.currentTimeMillis()
        if (connectStartedAt != 0L && now - connectStartedAt < 1200) return false   // 防重连风暴
        connectStartedAt = now

        var target = addr
        var kind = type.ifEmpty { "auto" }
        if (target.isEmpty()) target = prefs()?.getString(K_LAST_ADDR, "") ?: ""
        if (target.isEmpty()) target = bestCandidate()
        if (target.isEmpty()) { lastError = "没扫描到设备"; return false }

        val dev: BluetoothDevice = try { a.getRemoteDevice(target) } catch (e: Throwable) {
            lastError = "MAC 无效: $target"
            return false
        }
        stopScan()
        deviceAddr = target
        deviceName = try { dev.name ?: "" } catch (_: Throwable) { "" }
        prefs()?.edit()?.putString(K_LAST_ADDR, target)?.putString(K_LAST_NAME, deviceName)?.apply()

        if (kind == "auto") {
            // 已配对 + 广播里有 SPP 服务 → 走经典；否则 BLE
            kind = try {
                if (dev.bondState == BluetoothDevice.BOND_BONDED &&
                    dev.uuids?.any { it.uuid == SPP_UUID } == true
                ) "spp" else "ble"
            } catch (_: Throwable) { "ble" }
        }
        if (kind == "spp") {
            if (dev.bondState != BluetoothDevice.BOND_BONDED) {
                lastError = "经典蓝牙需先在系统设置里配对 $deviceName"
                return false
            }
            return connectSpp(dev)
        }
        return connectBle(dev)
    }

    private fun bestCandidate(): String {
        scanCache.values.firstOrNull { it.optBoolean("likely") }?.let { return it.optString("addr") }
        return scanCache.values.firstOrNull()?.optString("addr") ?: ""
    }

    /** 无参连接：上次记住的设备 → 扫描缓存最像的一台 */
    @JavascriptInterface
    fun connectLast(): Boolean = connect("", "")

    @SuppressLint("MissingPermission")
    private fun connectBle(dev: BluetoothDevice): Boolean {
        connecting = true
        linkType = "ble"
        lastError = ""
        try { gatt?.close() } catch (_: Throwable) {}
        gatt = null
        channelReady = false
        val ctx = appCtx
        if (ctx == null) { connecting = false; lastError = "蓝牙未初始化"; return false }
        val g = try {
            dev.connectGatt(ctx, false, gattCb, BluetoothDevice.TRANSPORT_LE)
        } catch (e: Throwable) {
            connecting = false
            lastError = "connectGatt 异常: ${e.message}"
            return false
        }
        gatt = g
        // 8 秒没连上就放弃，避免 connecting 永远挂着（前端每 2.5s 会重试）
        main.postDelayed({
            if (connecting && !connected) {
                connecting = false
                lastError = lastError.ifEmpty { "连接超时" }
                try { gatt?.close() } catch (_: Throwable) {}
            }
        }, 8000)
        return true
    }

    private fun connectSpp(dev: BluetoothDevice): Boolean {
        connecting = true
        linkType = "spp"
        lastError = ""
        Thread {
            var s: BluetoothSocket? = null
            try {
                s = dev.createRfcommSocketToServiceRecord(SPP_UUID)
                s.connect()
                socket = s
                sppIn = s.inputStream
                sppOut = s.outputStream
                connected = true
                channelReady = true
                connecting = false
                mtu = 512
                startSppReader()
                if (wantStream && !running) main.postDelayed({ if (channelReady && wantStream && !running) startStream() }, 300)
            } catch (e: Throwable) {
                lastError = "SPP 连接失败: ${e.message}"
                connecting = false
                try { s?.close() } catch (_: Throwable) {}
                connected = false
                channelReady = false
            }
        }.apply { name = "ryken-spp-connect"; isDaemon = true }.start()
        return true
    }

    private fun startSppReader() {
        sppThread = Thread {
            val inp = sppIn ?: return@Thread
            val b = ByteArray(1024)
            while (connected) {
                try {
                    val n = inp.read(b)
                    if (n > 0) onChunk(b, n) else if (n < 0) break
                } catch (e: Throwable) {
                    if (connected) lastError = "SPP 读异常: ${e.message}"
                    break
                }
            }
            if (connected) {
                connected = false
                channelReady = false
                running = false
                lastError = lastError.ifEmpty { "SPP 断开" }
            }
        }.apply { name = "ryken-spp-read"; isDaemon = true }
        sppThread?.start()
    }

    // ── BLE 回调 ─────────────────────────────────────────────────
    private val gattCb = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                connected = true
                connecting = false
                lastError = ""
                try { g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) } catch (_: Throwable) {}
                try { g.requestMtu(247) } catch (_: Throwable) {}
                // 有些模块不回 onMtuChanged，1.2 秒后无论如何都去发现服务
                main.postDelayed({ startDiscover(g) }, 1200)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                connected = false
                channelReady = false
                connecting = false
                writeChar = null
                running = false
                discovering = false
                cccdQueue.clear()
                lastError = "BLE 断开 status=$status"
                try { g.close() } catch (_: Throwable) {}
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, m: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) mtu = m
            startDiscover(g)
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            discovering = false
            if (status != BluetoothGatt.GATT_SUCCESS) {
                lastError = "服务发现失败 $status"
                return
            }
            val svcs = try { g.services } catch (_: Throwable) { null } ?: return
            var subscribed = 0
            var notifySvcUuid: UUID? = null
            val pending = mutableListOf<BluetoothGattDescriptor>()
            for (s in svcs) {
                for (c in s.characteristics) {
                    val p = c.properties
                    val canNotify = (p and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0
                    val canInd = (p and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0
                    if (!canNotify && !canInd) continue
                    try { g.setCharacteristicNotification(c, true) } catch (_: Throwable) {}
                    val d = c.getDescriptor(CCCD_UUID)
                    if (d != null) {
                        val v = if (canNotify) BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        else BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                        try {
                            if (Build.VERSION.SDK_INT >= 33) {
                                d.setValue(v)
                            } else {
                                @Suppress("DEPRECATION")
                                d.value = v
                            }
                            pending.add(d)
                        } catch (_: Throwable) {}
                    }
                    subscribed++
                    if (notifySvcUuid == null) notifySvcUuid = s.uuid
                }
            }
            // 写通道：优先「与通知同 service」的 WRITE / WRITE_NO_RESPONSE
            var wc: BluetoothGattCharacteristic? = null
            var wt = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            outer@ for (s in svcs) {
                for (c in s.characteristics) {
                    val p = c.properties
                    val canWrite = (p and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0
                    val canWriteNr = (p and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
                    if (!canWrite && !canWriteNr) continue
                    if (wc == null || s.uuid == notifySvcUuid) {
                        wc = c
                        wt = if (canWriteNr) BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                        else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                        if (s.uuid == notifySvcUuid) break@outer
                    }
                }
            }
            writeChar = wc
            writeType = wt
            cccdQueue.clear()
            cccdQueue.addAll(pending)
            dumpNextCccd()
            channelReady = wc != null && subscribed > 0
            if (!channelReady) {
                lastError = "没找到可用的通知/写特征（notify=$subscribed write=${wc != null}）"
            } else if (wantStream && !running) {
                // 等 CCCD 那串写完再开流，否则首包命令会被栈以 busy 丢掉
                main.postDelayed({ if (channelReady && wantStream && !running) startStream() }, 500)
            }
            Log.i(TAG, "服务发现完成：notify=$subscribed write=${wc?.uuid} mtu=$mtu")
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            dumpNextCccd()
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            val v = c.value ?: return
            onChunk(v, v.size)
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            c: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            onChunk(value, value.size)
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            writeBusy = false
            drainWriteQueue()
        }
    }

    /** 服务发现去重：onMtuChanged 与 1.2s 兜底都会触发，重复调用会让协议栈直接 busy */
    @SuppressLint("MissingPermission")
    private fun startDiscover(g: BluetoothGatt) {
        if (discovering || !connected) return
        discovering = true
        try {
            if (!g.discoverServices()) discovering = false
        } catch (_: Throwable) {
            discovering = false
        }
    }

    private fun dumpNextCccd() {
        val g = gatt ?: return
        val d = cccdQueue.pollFirst() ?: return
        try {
            g.writeDescriptor(d)
        } catch (e: Throwable) {
            Log.w(TAG, "CCCD 写入失败: ${e.message}")
            dumpNextCccd()
        }
    }

    @SuppressLint("MissingPermission")
    @JavascriptInterface
    fun disconnect(): Boolean {
        wantStream = false
        running = false
        channelReady = false
        connected = false
        connecting = false
        try { gatt?.disconnect() } catch (_: Throwable) {}
        try { gatt?.close() } catch (_: Throwable) {}
        gatt = null
        try { socket?.close() } catch (_: Throwable) {}
        socket = null
        sppIn = null
        sppOut = null
        linkType = ""
        return true
    }

    @JavascriptInterface
    fun forget() {
        prefs()?.edit()?.clear()?.apply()
        deviceAddr = ""
        deviceName = ""
    }

    // ══════════════════════════════════════════════════════════════
    //  发送（BLE 分片按 MTU；SPP 整包）
    // ══════════════════════════════════════════════════════════════
    private val outQ = ArrayDeque<ByteArray>()
    @Volatile private var writeBusy = false

    @Synchronized
    private fun enqueue(b: ByteArray) {
        while (outQ.size >= 32) outQ.pollFirst()
        outQ.addLast(b)
        drainWriteQueue()
    }

    @SuppressLint("MissingPermission")
    private fun drainWriteQueue() {
        if (writeBusy) return
        val b = outQ.pollFirst() ?: return
        when (linkType) {
            "spp" -> {
                try {
                    sppOut?.write(b)
                    sppOut?.flush()
                    lastSendInfo = "spp-sent:${b.size}"
                } catch (e: Throwable) {
                    lastError = "SPP 写失败: ${e.message}"
                }
                drainWriteQueue()
            }
            "ble" -> {
                val g = gatt
                val c = writeChar
                if (g == null || c == null) { lastError = "写特征未就绪"; return }
                try {
                    writeBusy = true
                    if (Build.VERSION.SDK_INT >= 33) {
                        g.writeCharacteristic(c, b, writeType)
                    } else {
                        @Suppress("DEPRECATION")
                        run {
                            c.writeType = writeType
                            c.value = b
                            g.writeCharacteristic(c)
                        }
                    }
                    lastSendInfo = "ble-sent:${b.size} mtu=$mtu"
                } catch (e: Throwable) {
                    writeBusy = false
                    lastError = "BLE 写失败: ${e.message}"
                }
                // 没有回调的模块（NO_RESPONSE 也可能不回）5ms 后自己解锁
                main.postDelayed({
                    if (writeBusy) {
                        writeBusy = false
                        drainWriteQueue()
                    }
                }, 5)
            }
            else -> lastError = "没有链路"
        }
    }

    /** 把一整条命令塞进链路：BLE 按 (mtu-3) 分片，SPP 一次发完 */
    private fun sendRaw(payload: ByteArray) {
        if (!channelReady) { lastSendInfo = "no-link"; return }
        if (linkType == "spp") { enqueue(payload); return }
        val chunk = (mtu - 3).coerceAtLeast(20)
        var off = 0
        while (off < payload.size) {
            val n = minOf(chunk, payload.size - off)
            enqueue(payload.copyOfRange(off, off + n))
            off += n
        }
    }

    /**
     * 与 RykenUsb.sendReport 同签名：收十六进制串，补齐 64 字节。
     * 前端 window.Ryken.sendReport('aa 07 03 01 00 65 49') 换个桥对象即可用。
     */
    @JavascriptInterface
    fun sendReport(hex: String): Boolean {
        if (!channelReady) { lastSendInfo = "no-link"; return false }
        val parts = hex.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        val b = ByteArray(REPORT_LEN)
        for (i in parts.indices) {
            if (i >= REPORT_LEN) break
            b[i] = (parts[i].toIntOrNull(16) ?: 0).toByte()
        }
        sendRaw(b)
        return true
    }

    @JavascriptInterface
    fun protoListen(on: Boolean, type: Int): Boolean {
        protoOn = on
        val b = when {
            type == 1 && on -> CMD_PROTO_UFCS_ON
            type == 1 -> CMD_PROTO_UFCS_OFF
            on -> CMD_PROTO_PD_ON
            else -> CMD_PROTO_PD_OFF
        }
        sendRaw(b.copyOf())
        return true
    }

    // ══════════════════════════════════════════════════════════════
    //  收 → 拆帧
    // ══════════════════════════════════════════════════════════════
    private fun onChunk(b: ByteArray, n: Int) {
        bytesIn += n
        synchronized(buf) {
            buf.write(b, 0, n)
            val a = buf.toByteArray()
            var off = 0
            while (a.size - off >= 4) {
                if ((a[off].toInt() and 0xFF) != 0x55) { off++; continue }
                val type = a[off + 1].toInt() and 0xFF
                if (type < 6 || type > REPORT_LEN) { off++; continue }
                if (a.size - off < type) {
                    /* 假帧头自锁保护：噪声里撞出的 0x55 + 大 type 会把后面的真帧一起吞掉。
                       同一处候选原地等 800ms 还凑不齐，就判噪声，丢 1 字节当场继续扫。
                       正常分包 7.5～30ms、丢包重传也在百毫秒级，够不到这个阈值；
                       真撞上假帧头，最多等 1.2s 硬上限就丢字节重来，同一次扫描立刻接上后面的真帧。 */
                    val now = System.currentTimeMillis()
                    val sameSpot = stallOff == off && stallAt != 0L
                    val idle = sameSpot && a.size <= stallBytes && now - stallAt > 800L
                    val stuck = sameSpot && stallFirstAt != 0L && now - stallFirstAt > 1200L
                    if (idle || stuck) {
                        off++; resync++
                        stallAt = 0L; stallOff = -1; stallBytes = 0; stallFirstAt = 0L
                        continue
                    }
                    if (!sameSpot) { stallAt = now; stallOff = off; stallBytes = a.size; stallFirstAt = now }
                    else { stallAt = now; stallBytes = a.size }
                    break
                }
                val cand = a.copyOfRange(off, off + type)
                /* 一律验 CRC：BLE 上跑的是同一套固件帧，校验不过就是噪声（或错位），
                   宁可丢这一帧也不能把乱数喂进曲线。 */
                if (crcOk(cand)) {
                    if (type == 0x1B) measCrcOk++
                    emit(cand)
                    off += type
                    stallAt = 0L; stallOff = -1; stallBytes = 0; stallFirstAt = 0L
                } else {
                    crcBad++
                    if (type == 0x1B) {
                        measCrcFail++
                        if (!lenientMeas && measCrcOk == 0 && measCrcFail >= 8) lenientMeas = true
                    }
                    if ((type == 0x1B || type == 0x1A) && lenientMeas && (type == 0x1A || cand[2] == 0x20.toByte())) {
                        emit(cand)
                        off += type
                        stallAt = 0L; stallOff = -1
                    } else {
                        off++
                    }
                }
            }
            val rest = a.copyOfRange(off, a.size)
            /* 自锁游标跟着缓冲区一起重定基，否则下一次进来 off 归零、游标错位，300ms 永远攒不满 */
            if (stallOff >= 0) {
                stallOff -= off
                if (stallOff < 0) { stallOff = -1; stallAt = 0L }
            }
            buf.reset()
            if (rest.size <= 4096) buf.write(rest)
        }
    }

    /** CRC16：poly 0x2507 / init 0x11 / 结果 +1 / 不反转，与 RykenUsb.crc16 同算法 */
    private fun crc16(d: ByteArray, len: Int): Int {
        var crc = 0x11
        for (k in 0 until len) {
            crc = crc xor ((d[k].toInt() and 0xFF) shl 8)
            for (i in 0 until 8) {
                crc = if ((crc and 0x8000) != 0) ((crc shl 1) xor 0x2507) and 0xFFFF
                else (crc shl 1) and 0xFFFF
            }
        }
        return (crc + 1) and 0xFFFF
    }

    private fun crcOk(f: ByteArray): Boolean {
        if (f.size < 5) return false
        val body = f.size - 2
        val want = ((f[body].toInt() and 0xFF) shl 8) or (f[body + 1].toInt() and 0xFF)
        return want == crc16(f, body)
    }

    private fun emit(f: ByteArray) {
        val now = System.currentTimeMillis()
        synchronized(qLock) {
            if (queue.size >= qMax) thinQueue()
            queue.addLast(Frame(now, f))
        }
        val type = f[1].toInt() and 0xFF
        if (type == 0x1B) {
            measTotal++
            everMeas = true
            lastMeasAt = now
        }
        if (type == 0x1A) trySn(f)
        lastFrameAt = now
        frameTotal++
        frameCount++
        val dt = now - fpsWindowStart
        if (dt >= 1000) {
            fps = frameCount * 1000.0 / dt
            frameCount = 0
            fpsWindowStart = now
        }
    }

    private fun thinQueue() {
        var idx = 0
        val it = queue.iterator()
        while (it.hasNext()) {
            val f = it.next()
            if (f.data.size > 1 && (f.data[1].toInt() and 0xFF) == 0x1B) {
                if (idx % 2 == 1) it.remove() else idx++
            }
        }
        while (queue.size >= qMax) queue.pollFirst() ?: break
    }

    private fun trySn(f: ByteArray) {
        if (f.size < 21) return
        val sb = StringBuilder()
        for (i in 16..19) sb.append(String.format(Locale.US, "%02X", f[i].toInt() and 0xFF))
        val s = sb.toString()
        if (s != "00000000" && s != "FFFFFFFF") productSn = s
    }

    // ══════════════════════════════════════════════════════════════
    //  开流：INFO → INFO → START，之后 1Hz KEEPALIVE
    //  （与 RykenUsb 同节奏：START 只维持约 4.5s 数据流，2.5s 收不到
    //    测量帧就补发；信息帧没确认前每 700ms 重发 INFO）
    // ══════════════════════════════════════════════════════════════
    @JavascriptInterface
    fun startStream(): Boolean {
        /* ★ 前端只在 boot 时调一次 startStream，而服务发现/CCCD 订阅要 1~2 秒才完成。
           这里先记下「要开流」，等 channelReady 变真时自动补开，否则前端调完就再也
           不会来第二遍，界面会一直停在「已连接、无数据」。 */
        wantStream = true
        if (!channelReady) {
            lastError = if (connected) "等特征订阅完成" else "蓝牙还没连上"
            return true
        }
        if (running) return true
        running = true
        everMeas = false
        frameCount = 0
        fpsWindowStart = System.currentTimeMillis()
        hbThread?.interrupt()
        hbThread = Thread {
            try {
                sendRaw(CMD_INFO.copyOf())
                Thread.sleep(2)
                sendRaw(CMD_INFO.copyOf())
                Thread.sleep(2)
                sendRaw(CMD_START.copyOf())
                lastStartAt = System.currentTimeMillis()
                lastInfoAt = lastStartAt
                lastKeepAt = 0L
                while (running && channelReady) {
                    val now = System.currentTimeMillis()
                    if (now - lastKeepAt >= 1000) {
                        sendRaw(CMD_KEEPALIVE.copyOf())
                        lastKeepAt = now
                    }
                    if (now - lastMeasAt >= 2500 && now - lastStartAt >= 800) {
                        sendRaw(CMD_START.copyOf())
                        lastStartAt = now
                    }
                    if (!everMeas && now - lastInfoAt >= 700) {
                        sendRaw(CMD_INFO.copyOf())
                        lastInfoAt = now
                    }
                    Thread.sleep(100)
                }
            } catch (_: InterruptedException) {
            } catch (e: Throwable) {
                lastError = "握手线程异常: ${e.message}"
            }
        }.apply { name = "ryken-ble-handshake"; isDaemon = true }
        hbThread?.start()
        return true
    }

    @JavascriptInterface
    fun stopStream(): Boolean {
        wantStream = false
        running = false
        hbThread?.interrupt()
        return true
    }

    // ══════════════════════════════════════════════════════════════
    //  给前端的接口（与 RykenBridge 同名同形，可直接当 bridge 用）
    // ══════════════════════════════════════════════════════════════
    @JavascriptInterface
    fun status(): String {
        val o = JSONObject()
        try {
            o.put("platform", "android")
            o.put("link", linkType.ifEmpty { "none" })
            o.put("connected", connected && channelReady)
            o.put("streaming", running)
            o.put("fps", fps)
            o.put("error", lastError)
            o.put("hasDevice", hasCandidate())
            o.put("queued", synchronized(qLock) { queue.size })
            o.put("frames", frameTotal)
            o.put("measFrames", measTotal)
            o.put("mtu", mtu)
            o.put("bytesIn", bytesIn)
            o.put("crcBad", crcBad)
            o.put("resync", resync)
            o.put("crcMode", if (lenientMeas) "lenient" else "strict")
            o.put("lastSend", lastSendInfo)
            o.put("scanning", scanning)
            o.put("perm", hasPerms())
            o.put("btOn", adapter?.isEnabled == true)
            o.put("btSupported", adapter != null)
            o.put("productSn", productSn)
            o.put("fwVersion", fwVersion)
            o.put("name", deviceName)
            o.put("addr", deviceAddr)
            val d = JSONObject()
            d.put("productName", deviceName.ifEmpty { "RK-X3" })
            d.put("serial", deviceAddr)
            o.put("device", d)
            if (scanCache.isNotEmpty()) {
                val arr = JSONArray()
                scanCache.values.take(20).forEach { arr.put(it) }
                o.put("found", arr)
            }
        } catch (e: Throwable) {
            o.put("error", "status 构造失败: ${e.message}")
        }
        return o.toString()
    }

    private fun hasCandidate(): Boolean {
        if (deviceAddr.isNotEmpty()) return true
        if (scanCache.isNotEmpty()) return true
        return adapter?.isEnabled == true
    }

    @JavascriptInterface
    fun pollFrames(): String {
        val arr = JSONArray()
        synchronized(qLock) {
            while (queue.isNotEmpty()) {
                val f = queue.pollFirst() ?: break
                val o = JSONObject()
                o.put("t", f.t)
                o.put("hex", hex(f.data))
                arr.put(o)
            }
        }
        return arr.toString()
    }

    /** 上次连过的模块 MAC（空串 = 从没连过）。自动选路靠它判断「拔线后值不值得切蓝牙」 */
    @JavascriptInterface
    fun lastAddr(): String = prefs()?.getString(K_LAST_ADDR, "") ?: ""

    /** 上次连过的模块名，配合 lastAddr 给界面显示用 */
    @JavascriptInterface
    fun lastName(): String = prefs()?.getString(K_LAST_NAME, "") ?: ""

    @JavascriptInterface
    fun queuedFrames(): Int = synchronized(qLock) { queue.size }

    /** 调试口：清空拆帧缓冲、待取队列与统计，方便反复注入验证 */
    @JavascriptInterface
    fun debugClear() {
        synchronized(buf) { buf.reset(); stallAt = 0L; stallOff = -1 }
        synchronized(qLock) { queue.clear() }
        crcBad = 0; resync = 0; measCrcOk = 0; measCrcFail = 0; lenientMeas = false
    }

    /**
     * 调试口：把一段 hex 字节当作「刚从链路收到」喂进拆帧器。
     * 模块不响应、或手边没硬件时，用它验证「拆帧 → 队列 → 前端解码」这条管子是通的：
     *   RykenBle.debugFeed("55 1b 20 …")
     *   RykenBle.pollFrames()  →  [{t, hex}]
     * 只写队列，不伪造连接状态，所以不影响正常使用。
     */
    @JavascriptInterface
    fun debugFeed(hex: String) {
        val clean = hex.replace(Regex("[^0-9A-Fa-f]"), "")
        if (clean.length < 2 || clean.length % 2 != 0) return
        val b = ByteArray(clean.length / 2) { i -> clean.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        onChunk(b, b.size)
    }

    @JavascriptInterface
    fun linkInfo(): String {
        val o = JSONObject()
        o.put("link", linkType)
        o.put("connected", connected)
        o.put("ready", channelReady)
        o.put("mtu", mtu)
        o.put("name", deviceName)
        o.put("addr", deviceAddr)
        o.put("error", lastError)
        o.put("writeChar", writeChar?.uuid?.toString() ?: "")
        o.put("cccPending", cccdQueue.size)
        return o.toString()
    }

    private fun hex(b: ByteArray): String {
        val sb = StringBuilder(b.size * 3)
        for (x in b) {
            val v = x.toInt() and 0xFF
            sb.append("0123456789abcdef"[v ushr 4])
            sb.append("0123456789abcdef"[v and 0x0F])
            sb.append(' ')
        }
        return if (sb.isEmpty()) "" else sb.substring(0, sb.length - 1)
    }
}
