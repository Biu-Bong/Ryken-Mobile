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
import android.os.SystemClock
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
import java.util.concurrent.FutureTask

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

    /* ── 官方 1.1.347 的固定通道（逆向确认，2026-12-09）─────────────────
       FFF1 通知（设备→手机）、FFF2 写入（手机→设备）、FFE1 备用写。
       写死优先，找不到再退回「属性位兜底」（遍历所有 NOTIFY 特征全订阅）。
       官方还带 3 秒静默自动 NOTIFY↔INDICATE 切换重试，这里一并实现。 */
    private val UUID_NOTIFY = safeUuid("0000fff1-0000-1000-8000-00805f9b34fb")
    private val UUID_WRITE = safeUuid("0000fff2-0000-1000-8000-00805f9b34fb")
    private val UUID_WRITE_ALT = safeUuid("0000ffe1-0000-1000-8000-00805f9b34fb")

    /** UUID 解析兜底：常量写错一个字符会让 <clinit> 抛 ExceptionInInitializerError，
        整个 App 启动即闪退（2026-11-12 踩过一次），所以这里再也不可能炸。 */
    private fun safeUuid(s: String): UUID =
        try { UUID.fromString(s) } catch (_: Throwable) { UUID(0L, 0L) }

    private const val PREF = "ryken-ble"
    private const val K_LAST_ADDR = "lastAddr"
    private const val K_LAST_NAME = "lastName"
    /* 配对码按设备分别记（官方 1.1.347 同策略）：每台模块的码不一样，
       在弹窗里给某台输过一次，下次这台直接用。key 后缀是 MAC。 */
    private const val K_PIN_PREFIX = "pin_"

    // ── 命令（64 字节负载）─────────────────────────────────────────
    /* ★ 2026-12-09：INFO / START 改为**动态构造**，对齐官方 1.1.347。
       原来写死 `aa 0a 00 1a 0a 09 0b 0f 5a 45` + `ready 33 32`，那是 USB 侧的固定
       时间戳与固定 check；官方 BLE 模块把「下发 INFO 的时间」掺进 check 当
       challenge-response，回错时间就握不上手 —— 表现就是「已连接、fps 0」。
       现在 INFO 带当前时间，收到 0x1A 后自己算 check 再回 ready。 */
    private val CMD_KEEPALIVE = cmd("aa 06 06 01 a6 97")
    private val CMD_PROTO_PD_ON = cmd("aa 07 03 01 00 65 49")
    private val CMD_PROTO_PD_OFF = cmd("aa 07 03 00 00 e7 b0")
    private val CMD_PROTO_UFCS_ON = cmd("aa 07 03 01 01 40 50")
    private val CMD_PROTO_UFCS_OFF = cmd("aa 07 03 00 01 c2 a9")

    // ── 握手状态 ─────────────────────────────────────────────────
    @Volatile private var handshakeDone = false
    @Volatile private var occupied = false          // 设备 status=1：被别的上位机占用
    @Volatile private var infoAttempts = 0
    @Volatile private var lastInfoTime: ByteArray? = null
    @Volatile private var prevInfoTime: ByteArray? = null
    @Volatile private var startParam: ByteArray? = null   // 上次 ready 用的 check（判重复帧）
    @Volatile var handshakeOk = false
        private set

    /** 当前时间（年%100, 月, 日, 时, 分）—— 官方 nowTime() 逐字节相同 */
    private fun nowTime(): ByteArray {
        val c = java.util.Calendar.getInstance()
        return byteArrayOf(
            (c.get(java.util.Calendar.YEAR) % 100).toByte(),
            (c.get(java.util.Calendar.MONTH) + 1).toByte(),
            c.get(java.util.Calendar.DAY_OF_MONTH).toByte(),
            c.get(java.util.Calendar.HOUR_OF_DAY).toByte(),
            c.get(java.util.Calendar.MINUTE).toByte()
        )
    }

    /** AA 0A 01 <时间5B> CRC16 —— 官方 infoCmd() 逐字节相同 */
    private fun infoCmd(t: ByteArray): ByteArray {
        val body = byteArrayOf(0xAA.toByte(), 0x0A, 0x01) + t
        val crc = crc16(body, body.size)
        return body + byteArrayOf((crc shr 8).toByte(), (crc and 0xFF).toByte())
    }

    /** CRC16(status | MCU(12) | SN(4) | 时间(5)) —— 官方 checkValue() 逐字节相同 */
    private fun checkValue(status: Int, mcu: ByteArray, sn: ByteArray, t: ByteArray): Int {
        val b = ByteArray(1 + mcu.size + sn.size + t.size)
        b[0] = status.toByte()
        System.arraycopy(mcu, 0, b, 1, mcu.size)
        System.arraycopy(sn, 0, b, 1 + mcu.size, sn.size)
        System.arraycopy(t, 0, b, 1 + mcu.size + sn.size, t.size)
        return crc16(b, b.size)
    }

    /** AA 0C FF "ready" <check2B> CRC16 —— 官方 readyCmd()，little=true 时 check 反序 */
    private fun readyCmd(check: Int, little: Boolean): ByteArray {
        val hi = (check shr 8).toByte()
        val lo = (check and 0xFF).toByte()
        val body = byteArrayOf(0xAA.toByte(), 0x0C, 0xFF.toByte(),
            0x72, 0x65, 0x61, 0x64, 0x79,
            if (little) lo else hi,
            if (little) hi else lo)
        val crc = crc16(body, body.size)
        return body + byteArrayOf((crc shr 8).toByte(), (crc and 0xFF).toByte())
    }

    private fun fmtVer(v: Int): String =
        if (v >= 100) String.format(Locale.US, "V%d.%02d", v / 100, v % 100)
        else String.format(Locale.US, "V%d.%d", v / 10, v % 10)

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
    @Volatile private var protoType = 0

    // ── BLE 对象 ─────────────────────────────────────────────────
    private var gatt: BluetoothGatt? = null
    private val connectionEpoch = BleConnectionEpoch<BluetoothGatt>()
    private var connectTimeoutTask: Runnable? = null
    private var discoverFallbackTask: Runnable? = null
    private var servicesDiscovered = false

    private fun <T> onBleThread(action: () -> T): T {
        if (Looper.myLooper() == main.looper) return action()
        val task = FutureTask<T> { action() }
        check(main.post(task)) { "BLE Handler stopped" }
        return task.get()
    }

    private fun cancelConnectionTasks() {
        connectTimeoutTask?.let { main.removeCallbacks(it) }
        discoverFallbackTask?.let { main.removeCallbacks(it) }
        connectTimeoutTask = null
        discoverFallbackTask = null
    }

    private fun retireGatt() {
        cancelConnectionTasks()
        connectionEpoch.invalidate()
        gattScheduler.clear()
        subscriptionChangeId++
        subscriptionsPending = 0
        subscriptionsEnabled = false
        connected = false
        connecting = false
        writeChar = null
        notifyUuid = null
        discovering = false
        servicesDiscovered = false
        synchronized(buf) { buf.reset() }
        channelReady = false
        running = false
        hbThread?.interrupt()
        try { gatt?.close() } catch (_: Throwable) {}
        gatt = null
    }
    private var writeChar: BluetoothGattCharacteristic? = null
    private var writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
    private var subscriptionsEnabled = false
    private var subscriptionsPending = 0
    private var subscriptionChangeId = 0L
    private val gattScheduler = BleGattScheduler(
        submit = ::submitGattOperation,
        schedule = { delay, action ->
            val task = Runnable { action() }
            main.postDelayed(task, delay)
            val cancel: () -> Unit = { main.removeCallbacks(task) }
            cancel
        },
        onFatal = { operation, reason ->
            lastError = "BLE 操作失败 id=${operation.id}: $reason"
            lastSendInfo = "ble-failed:${operation.id}"
            retireGatt()
            handshakeDone = false
            handshakeOk = false
            val retryEpoch = connectionEpoch.current
            val addr = deviceAddr
            main.postDelayed({
                if (retryEpoch == connectionEpoch.current && wantStream) connect(addr, "ble")
            }, 1200)
        },
        onAccepted = { operation ->
            lastSendInfo = "ble-accepted:${operation.id}:${operation.request.value.size} mtu=$mtu"
        },
        onCompleted = { operation ->
            lastSendInfo = "ble-complete:${operation.id}:${operation.request.value.size}"
        }
    )

    /* ── CCCD 模式自动切换（对齐官方）──────────────────────────────
       1 = NOTIFY，2 = INDICATE。3 秒收不到任何字节就换一种模式重写 CCCD，
       有些模块只认其中一种；换过一轮还不行就保持不动，靠重连兜底。 */
    @Volatile private var notifyMode = 1
    private var notifyUuid: UUID? = null
    @Volatile private var lastNotifyCountAt = 0L
    private var modeSwitched = false

    // ── SPP 对象 ─────────────────────────────────────────────────
    private var socket: BluetoothSocket? = null
    private var sppIn: InputStream? = null
    private var sppOut: OutputStream? = null
    private val sppWriteLock = Any()
    private var sppThread: Thread? = null

    // ── 扫描缓存（addr → 描述）───────────────────────────────────
    private val scanCache = LinkedHashMap<String, JSONObject>()
    @Volatile private var scanning = false
    @Volatile private var scanStopAt = 0L
    /* ★ 2026-12-10（构建 204 · A1）：scanStopAt 原来只写不读，到点也不会停，
       扫描一直开着直到进程死掉。现在每次 startScan 排一个到点停的任务。 */
    private var scanStopTask: Runnable? = null
    /* ★ 2026-12-10（构建 204 · A8）：autoConnect 排的那个 6 秒后「扫到唯一一台就连」
       的任务，原来没保存句柄。forget() 清完 scanCache 它还在队列里，
       6 秒后照样跑一次 connect，「忘记」完又自己连回来。现在存句柄并在 forget/stopScan 里取消。 */
    private var autoConnTask: Runnable? = null

    // ── 帧队列 ───────────────────────────────────────────────────
    private val qLock = Any()
    private val queue = ArrayDeque<Frame>()
    /* ★ 2026-12-10（构建 192）：实测 6000 太深。手机息屏或切后台时 WebView 的
       setInterval 被系统降频到 1 Hz 甚至暂停，泵不跑，队列却按 167 帧/s 猛涨，
       6000 条 = 36 秒存量；一回到前台要一口气排空，期间 UI 读数全是滞后的旧值
       （实测 queued 5800、fps 显示 39 而实际 167）。
       收到 1200：正常前台消费 50ms 一次、一次 ~9 条，队列稳定在个位数；
       真掉到后台也只是攒 7 秒，回来立刻追平，不会糊一大段历史。 */
    private val qMax = 1200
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
    @Volatile var mcuId = ""
        private set
    @Volatile var hwVer = -1
        private set

    /* ── 型号识别（2026-12-09）──────────────────────────────────────
       广播名一律是 RKX3-BLE，X3 与 X3 Pro 靠广播分不开。官方 1.1.347 的判据是
       测量帧里的温度字段：X3 没有温度传感器，固件恒定上报 10000 这个哨兵；
       Pro 有传感器，上报真实摄氏度（几十）。
       所以型号只能等第一帧有效测量帧到达后才能定，这里缓存下来给前端。 */
    @Volatile var modelName = ""
        private set
    @Volatile var lastTemp = -1
        private set
    private var tempSamples = 0
    private var zeroSamples = 0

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

    /** 权限结果回调：授权后立刻开扫，拒绝就记一笔（前端状态行显示待授权） */
    fun onPermissionResult(granted: Boolean) {
        if (granted) {
            lastError = ""
            Log.i(TAG, "蓝牙权限已授予")
        } else {
            lastError = "蓝牙权限被拒绝"
            Log.w(TAG, lastError)
        }
    }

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

        /* ── 设备判定（2026-12-09 对齐官方 1.1.347）──────────────────
           官方只认两种：
             1) 名字里含 RKX3（默认关键词，可在设置里改）
             2) 广播里带透传服务 0000fff* / 0000ffe*
           第 2 条是关键：模块广播名可能是空的（还没连上就读不到名字），
           但服务 UUID 一定在广播包/扫描响应里，靠它才认得出来。 */
        val up = nm.uppercase(Locale.US)
        var svcHit = false
        try {
            val uuids = r.scanRecord?.serviceUuids
            if (uuids != null) {
                for (p in uuids) {
                    val s = p.uuid.toString().lowercase(Locale.US)
                    if (s.startsWith("0000fff") || s.startsWith("0000ffe")) { svcHit = true; break }
                }
            }
        } catch (_: Throwable) {}
        val nameHit = up.contains("RKX3") || up.contains("RYKEN") || up.contains("RK-")
        o.put("likely", nameHit || svcHit)
        o.put("bySvc", svcHit)
        if (svcHit) o.put("svc", "fff*/ffe*")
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
            val dur = durationMs.coerceAtLeast(3000)
            scanStopAt = System.currentTimeMillis() + dur
            /* ★ 到点真停：原来 scanStopAt 只写不读，扫描一直开着。
               用 main handler 而不新开线程，与 stopScan 同一个 Looper 不会并发改 scanning。 */
            scanStopTask?.let { main.removeCallbacks(it) }
            val task = Runnable {
                if (scanning) {
                    try { scanner?.stopScan(scanCb) } catch (_: Throwable) {}
                    scanning = false
                }
            }
            scanStopTask = task
            main.postDelayed(task, dur.toLong())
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
        scanStopTask?.let { main.removeCallbacks(it) }
        scanStopTask = null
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
        if (Looper.myLooper() != main.looper) return onBleThread { connect(addr, type) }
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
        /* 优先官方判据命中（名字含 RKX3，或广播带 fff 系透传服务）里信号最强的一台 */
        scanCache.values
            .filter { it.optBoolean("likely") }
            .maxByOrNull { it.optInt("rssi") }
            ?.let { return it.optString("addr") }
        return scanCache.values.maxByOrNull { it.optInt("rssi") }?.optString("addr") ?: ""
    }

    /** 扫描命中数：0 台 = 还没搜到；1 台 = 直接连；≥2 台 = 交给前端弹窗让用户选 */
    @JavascriptInterface
    fun likelyCount(): Int = scanCache.values.count { it.optBoolean("likely") }

    /**
     * 从**系统已配对列表**里找目标模块（2026-12-09）。
     * 用户已经在系统设置里配对过，已配对设备不一定在扫描结果里出现（不主动广播时搜不到），
     * 所以先查这里：名字含 RKX3 就直接连，省掉一轮扫描。返回 MAC，找不到返回空串。
     */
    @SuppressLint("MissingPermission")
    private fun bondedCandidate(): String {
        val a = adapter ?: return ""
        val list = try { a.bondedDevices } catch (_: Throwable) { null } ?: return ""
        val hit = list.firstOrNull { d ->
            val n = try { d.name ?: "" } catch (_: Throwable) { "" }
            n.uppercase(Locale.US).contains("RKX3") || n.uppercase(Locale.US).contains("RYKEN")
        }
        return hit?.address ?: ""
    }

    /** 无参连接：上次记住的设备 → 扫描缓存最像的一台 */
    @JavascriptInterface
    fun connectLast(): Boolean = connect("", "")

    /**
     * 开机自动连接（2026-12-09）：不再要用户点开关/点扫描。
     * 顺序：
     *   1) 有权限 → 先试上次连过的 MAC（连过就秒连，不用等扫描）
     *   2) 没连上 → 起一轮 8 秒扫描，扫到就自动连
     *   3) 扫到多台 → 不动，让前端弹窗让用户挑
     * 蓝牙开关、扫描开关全部去掉，进来就这一个动作。
     */
    @SuppressLint("MissingPermission")
    @JavascriptInterface
    fun autoConnect(): Boolean {
        if (Looper.myLooper() != main.looper) return onBleThread { autoConnect() }
        if (!hasPerms()) {
            lastError = "缺少蓝牙权限"
            try { permRequester?.invoke() } catch (_: Throwable) {}
            return false
        }
        if (!adapterOk()) return false
        if (connected || connecting) return true
        wantStream = true

        val last = prefs()?.getString(K_LAST_ADDR, "") ?: ""
        if (last.isNotEmpty()) {
            if (connect(last, "ble")) return true
        }
        /* 系统已配对列表：用户就是这么连的（手机系统里已配对），这里直接拿 MAC 连，
           省掉一轮 9 秒扫描。模块不广播时扫描根本搜不到，只能靠这条。 */
        val bonded = bondedCandidate()
        if (bonded.isNotEmpty() && connect(bonded, "ble")) return true

        // 最后才扫：扫到唯一一台自动连，多台等前端弹窗
        startScan(9000)
        autoConnTask?.let { main.removeCallbacks(it) }
        val task = Runnable {
            if (connected || connecting) return@Runnable
            val n = likelyCount()
            if (n == 1) connect("", "ble")     // 只有一台，直接连
            // n >= 2：等前端弹窗让用户选；n == 0：等下一轮
        }
        autoConnTask = task
        main.postDelayed(task, 6000)
        return true
    }

    @SuppressLint("MissingPermission")
    private fun connectBle(dev: BluetoothDevice): Boolean {
        connecting = true
        linkType = "ble"
        lastError = ""
        retireGatt()
        val epoch = connectionEpoch.current
        connecting = true
        val ctx = appCtx
        if (ctx == null) { connecting = false; lastError = "蓝牙未初始化"; return false }
        val g = try {
            dev.connectGatt(ctx, false, newGattCallback(epoch), BluetoothDevice.TRANSPORT_LE)
        } catch (e: Throwable) {
            connecting = false
            lastError = "connectGatt 异常: ${e.message}"
            return false
        }
        if (g == null || !connectionEpoch.bind(epoch, g)) {
            connecting = false
            lastError = "connectGatt 未返回有效实例"
            return false
        }
        gatt = g
        gattScheduler.reset(epoch)
        val timeout = Runnable {
            if (connectionEpoch.matches(epoch, g) && connecting && !connected) {
                connecting = false
                lastError = lastError.ifEmpty { "连接超时" }
                retireGatt()
            }
        }
        connectTimeoutTask = timeout
        main.postDelayed(timeout, 8000)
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
    private fun newGattCallback(epoch: Long) = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            main.post {
                if (!connectionEpoch.matches(epoch, g)) return@post
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                cancelConnectionTasks()
                connected = true
                connecting = false
                lastError = ""
                /* 新一轮连接：握手状态全部归零，否则上一条链路的 handshakeDone
                   会让本轮的 INFO 直接不发了（watchdog 重连后必踩） */
                handshakeDone = false
                handshakeOk = false
                occupied = false
                infoAttempts = 0
                modeSwitched = false
                notifyMode = 1
                bytesIn = 0L
                lastInfoTime = null
                prevInfoTime = null
                startParam = null
                /* ★ 2026-12-10（构建 187）：设备身份与统计量也必须归零。
                   原来这里不清，换一台表连上来以后：
                     · mtu 还是上一台的 247，实际协商成 23 → 每包塞不下 27B 帧要分包，
                       界面却显示 247，用户只看到 fps 掉、queued 涨，以为是信号差；
                     · modelName 非空 → sniffTemp 里 `if (modelName.isNotEmpty()) return`
                       直接短路，新型号永远识别不出来，X3 会被当成 X3 Pro 显示；
                     · productSn / fwVersion / mcuId / hwVer 全是上一台的值。 */
                mtu = 23
                lastPriority = -1
                lastPriorityAt = 0L                 // 待协商值，onMtuChanged 成功后才覆盖
                productSn = ""
                fwVersion = ""
                mcuId = ""
                hwVer = -1
                modelName = ""
                lastTemp = -1
                tempSamples = 0
                zeroSamples = 0
                crcBad = 0L
                resync = 0L
                measCrcOk = 0
                measCrcFail = 0
                lenientMeas = false
                frameTotal = 0L
                measTotal = 0L
                frameCount = 0
                fpsWindowStart = System.currentTimeMillis()
                fps = 0.0
                synchronized(qLock) { queue.clear() }
                try { g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) } catch (_: Throwable) {}
                try { g.requestMtu(247) } catch (_: Throwable) {}
                // 有些模块不回 onMtuChanged，1.2 秒后无论如何都去发现服务
                val fallback = Runnable {
                    if (connectionEpoch.matches(epoch, g)) startDiscover(g)
                }
                discoverFallbackTask = fallback
                main.postDelayed(fallback, 1200)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                connected = false
                channelReady = false
                connecting = false
                writeChar = null
                running = false
                discovering = false
                handshakeDone = false
                handshakeOk = false
                lastError = "BLE 断开 status=$status"
                retireGatt()
            }
        
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, m: Int, status: Int) {
            main.post {
                if (!connectionEpoch.matches(epoch, g)) return@post
            if (status == BluetoothGatt.GATT_SUCCESS) mtu = m
            startDiscover(g)
        
            }
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            main.post {
                if (!connectionEpoch.matches(epoch, g)) return@post
            discovering = false
            if (status != BluetoothGatt.GATT_SUCCESS) {
                lastError = "服务发现失败 $status"
                return@post
            }
            servicesDiscovered = true
            discoverFallbackTask?.let { main.removeCallbacks(it) }
            discoverFallbackTask = null
            val svcs = try { g.services } catch (_: Throwable) { null } ?: return@post
            var subscribed = 0
            var notifySvcUuid: UUID? = null
            val pending = mutableListOf<BluetoothGattDescriptor>()

            /* ── 通道选择（2026-12-09 对齐官方 1.1.347）─────────────────
               官方写死 FFF1 通知 / FFF2 写入 / FFE1 备用写。
               先找写死的那几个；一个都找不到才退回「遍历所有 NOTIFY 全订阅」，
               这样换成任意串口透传模块也还能跑。 */
            var notifyChar: BluetoothGattCharacteristic? = null
            var writeCharFound: BluetoothGattCharacteristic? = null
            for (s in svcs) {
                for (c in s.characteristics) {
                    val p = c.properties
                    val canNotify = (p and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0
                    val canInd = (p and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0
                    val canWrite = (p and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0
                    val canWriteNr = (p and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
                    if (notifyChar == null && (canNotify || canInd)) {
                        if (c.uuid == UUID_NOTIFY) { notifyChar = c; notifySvcUuid = s.uuid }
                    }
                    if (writeCharFound == null && (canWrite || canWriteNr)) {
                        if (c.uuid == UUID_WRITE || c.uuid == UUID_WRITE_ALT) writeCharFound = c
                    }
                }
            }
            val pinned = notifyChar != null

            // 订阅：pinned 模式只订 FFF1；否则退回全遍历
            val targets = if (pinned) listOf(notifyChar!!) else buildList {
                for (s in svcs) for (c in s.characteristics) {
                    val p = c.properties
                    if ((p and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0 ||
                        (p and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0) add(c)
                }
            }
            for (c in targets) {
                val p = c.properties
                val canNotify = (p and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0
                val canInd = (p and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0
                if (!canNotify && !canInd) continue
                val localEnabled = try { g.setCharacteristicNotification(c, true) } catch (_: Throwable) { false }
                if (!localEnabled) continue
                val d = c.getDescriptor(CCCD_UUID)
                if (d != null) {
                    /* notifyMode：1=NOTIFY，2=INDICATE。官方 3 秒没收到字节就换模式重写一次，
                       有些模块 CCCD 只认其中一种。 */
                    val v = if (notifyMode == 2 && canInd) BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                    else if (canNotify) BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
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
                if (notifySvcUuid == null) notifySvcUuid = c.service?.uuid
            }
            // 写通道：pinned 命中就用它，否则挑「与通知同 service」的写特征
            var wc: BluetoothGattCharacteristic? = writeCharFound
            var wt = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            if (wc == null) {
                outer@ for (s in svcs) {
                    for (c in s.characteristics) {
                        val p = c.properties
                        val canWrite = (p and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0
                        val canWriteNr = (p and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
                        if (!canWrite && !canWriteNr) continue
                        if (wc == null || s.uuid == notifySvcUuid) {
                            wc = c
                            if (s.uuid == notifySvcUuid) break@outer
                        }
                    }
                }
            }
            wc?.let {
                val p = it.properties
                wt = if ((p and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0)
                    BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            }
            writeChar = wc
            writeType = wt
            notifyUuid = notifyChar?.uuid
            lastNotifyCountAt = System.currentTimeMillis()
            if (wc == null || subscribed == 0 || pending.isEmpty()) {
                lastError = "没找到可用的通知/写特征（notify=$subscribed write=${wc != null}）"
            } else {
                queueSubscriptions(pending, true)
            }
            Log.i(TAG, "服务发现完成：pinned=$pinned notify=$subscribed write=${wc?.uuid} mtu=$mtu")
        
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            main.post {
                if (!connectionEpoch.matches(epoch, g)) return@post
            gattScheduler.complete(epoch, d, true, status == BluetoothGatt.GATT_SUCCESS)
        
            }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            val value = c.value?.copyOf() ?: return
            main.post {
                if (connectionEpoch.matches(epoch, g)) onChunk(value, value.size)
            }
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            c: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            val snapshot = value.copyOf()
            main.post {
                if (connectionEpoch.matches(epoch, g)) onChunk(snapshot, snapshot.size)
            }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            main.post {
                if (!connectionEpoch.matches(epoch, g)) return@post
            gattScheduler.complete(epoch, c, false, status == BluetoothGatt.GATT_SUCCESS)
        
            }
        }
    }

    /** 服务发现去重：onMtuChanged 与 1.2s 兜底都会触发，重复调用会让协议栈直接 busy */
    @SuppressLint("MissingPermission")
    private fun startDiscover(g: BluetoothGatt) {
        if (g !== gatt || discovering || servicesDiscovered || !connected) return
        discovering = true
        try {
            if (!g.discoverServices()) discovering = false
        } catch (_: Throwable) {
            discovering = false
        }
    }

    private fun queueSubscriptions(descriptors: List<BluetoothGattDescriptor>, enable: Boolean): Boolean {
        val epoch = connectionEpoch.current
        val change = ++subscriptionChangeId
        subscriptionsPending = descriptors.size
        subscriptionsEnabled = false
        channelReady = false
        running = false
        hbThread?.interrupt()
        val requests = descriptors.map { descriptor ->
            @Suppress("DEPRECATION")
            val value = descriptor.value?.copyOf() ?: ByteArray(0)
            BleGattScheduler.Request(descriptor, BleGattScheduler.Kind.DESCRIPTOR, value) {
                if (change == subscriptionChangeId && epoch == connectionEpoch.current) {
                    subscriptionsPending--
                    if (subscriptionsPending == 0) {
                        subscriptionsEnabled = enable
                        channelReady = enable && connected && writeChar != null
                        if (channelReady && wantStream) startStream()
                    }
                }
            }
        }
        val admitted = gattScheduler.enqueueBatch(epoch, requests)
        if (!admitted) {
            subscriptionsPending = 0
            lastError = "CCCD 队列拒绝整批订阅操作"
        }
        return admitted
    }

    @SuppressLint("MissingPermission")
    private fun submitGattOperation(operation: BleGattScheduler.Operation): BleGattScheduler.Acceptance {
        val g = gatt ?: return BleGattScheduler.Acceptance.UNCERTAIN
        if (!connectionEpoch.matches(operation.epoch, g)) return BleGattScheduler.Acceptance.UNCERTAIN
        val request = operation.request
        val accepted = if (request.kind == BleGattScheduler.Kind.DESCRIPTOR) {
            val descriptor = request.target as BluetoothGattDescriptor
            if (Build.VERSION.SDK_INT >= 33) {
                g.writeDescriptor(descriptor, request.value) == BluetoothGatt.GATT_SUCCESS
            } else {
                @Suppress("DEPRECATION")
                run { descriptor.value = request.value; g.writeDescriptor(descriptor) }
            }
        } else {
            val characteristic = request.target as BluetoothGattCharacteristic
            val type = if (request.kind == BleGattScheduler.Kind.WRITE_NO_RESPONSE)
                BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            if (Build.VERSION.SDK_INT >= 33) {
                g.writeCharacteristic(characteristic, request.value, type) == BluetoothGatt.GATT_SUCCESS
            } else {
                @Suppress("DEPRECATION")
                run {
                    characteristic.writeType = type
                    characteristic.value = request.value
                    g.writeCharacteristic(characteristic)
                }
            }
        }
        return if (accepted) BleGattScheduler.Acceptance.ACCEPTED else BleGattScheduler.Acceptance.REJECTED
    }

    // ══════════════════════════════════════════════════════════════
    //  看门狗：静默切 CCCD 模式 + 自动重连（2026-12-09，对齐官方）
    // ══════════════════════════════════════════════════════════════
    private var dogThread: Thread? = null
    @Volatile private var lastReconnectAt = 0L

    private fun startWatchdog() {
        if (dogThread?.isAlive == true) return
        dogThread = Thread {
            while (!Thread.currentThread().isInterrupted) {
                try { Thread.sleep(1000) } catch (_: InterruptedException) { break }
                val expected = connectionEpoch.current
                main.post {
                    if (expected != connectionEpoch.current || !wantStream || linkType != "ble") return@post
                    val now = System.currentTimeMillis()
                    if (channelReady && !modeSwitched && connected &&
                        now - lastNotifyCountAt > 3000 && bytesIn == 0L) {
                        modeSwitched = true
                        notifyMode = if (notifyMode == 1) 2 else 1
                        Log.i(TAG, "3s 静默，切换 CCCD 模式为 $notifyMode 重写")
                        rewriteCccd()
                    }
                    if (connected && now - lastReconnectAt > 30000) {
                        val stuck = (!handshakeDone && now - connectStartedAt > 30000) ||
                            (handshakeDone && lastMeasAt > 0 && now - lastMeasAt > 30000)
                        if (stuck) {
                            lastReconnectAt = now
                            lastError = if (handshakeDone) "30s 无测量帧，自动重连" else "30s 未握手，自动重连"
                            Log.i(TAG, lastError)
                            val addr = deviceAddr
                            retireGatt()
                            handshakeDone = false; handshakeOk = false
                            modeSwitched = false; notifyMode = 1; bytesIn = 0
                            val reconnectEpoch = connectionEpoch.current
                            main.postDelayed({
                                if (reconnectEpoch == connectionEpoch.current && wantStream) connect(addr, "ble")
                            }, 1200)
                        }
                    }
                }
            }
        }.apply { name = "ryken-ble-watchdog"; isDaemon = true }
        dogThread?.start()
    }

    /** 按当前 notifyMode 重写一次 CCCD（3 秒静默时用；只针对已绑定的通知特征） */
    @SuppressLint("MissingPermission")
    private fun rewriteCccd() {
        val expected = connectionEpoch.current
        if (Looper.myLooper() != main.looper) {
            main.post { if (expected == connectionEpoch.current) rewriteCccd() }
            return
        }
        val g = gatt ?: return
        val u = notifyUuid ?: return
        try {
            val all = g.services ?: return
            var target: BluetoothGattCharacteristic? = null
            for (s in all) {
                target = s.getCharacteristic(u)
                if (target != null) break
            }
            val c = target ?: return
            g.setCharacteristicNotification(c, true)
            val d = c.getDescriptor(CCCD_UUID) ?: return
            val v = if (notifyMode == 2) BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            else BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            @Suppress("DEPRECATION")
            d.value = v
            queueSubscriptions(listOf(d), true)
        } catch (e: Throwable) {
            Log.w(TAG, "CCCD 重写失败: ${e.message}")
        }
    }

    @SuppressLint("MissingPermission")
    @JavascriptInterface
    fun disconnect(): Boolean {
        if (Looper.myLooper() != main.looper) return onBleThread { disconnect() }
        wantStream = false
        running = false
        channelReady = false
        connected = false
        connecting = false
        try { gatt?.disconnect() } catch (_: Throwable) {}
        retireGatt()
        try { socket?.close() } catch (_: Throwable) {}
        socket = null
        sppIn = null
        sppOut = null
        linkType = ""
        return true
    }

    /* ★ 2026-12-10（构建 187）：原来只清 prefs 与两个字段。
       断开连接、停扫描、清扫描缓存、清设备身份全都没做 ——
       「忘记设备」之后 watchdog 还在跑，设备还连着，扫描缓存里那台还在，
       下一次 autoConnect 又把它捞回来。现在一并清干净。 */
    @SuppressLint("MissingPermission")
    @JavascriptInterface
    fun forget() {
        if (Looper.myLooper() != main.looper) { onBleThread { forget() }; return }
        /* ★ 先取消 autoConnect 排的 6 秒任务，否则清完它还会跑一次 connect */
        autoConnTask?.let { main.removeCallbacks(it) }
        autoConnTask = null
        try { stopScan() } catch (_: Throwable) {}
        try { disconnect() } catch (_: Throwable) {}
        prefs()?.edit()?.clear()?.apply()
        deviceAddr = ""
        deviceName = ""
        scanCache.clear()
        synchronized(qLock) { queue.clear() }
        productSn = ""
        fwVersion = ""
        mcuId = ""
        hwVer = -1
        modelName = ""
        lastTemp = -1
        tempSamples = 0
        zeroSamples = 0
        frameTotal = 0L
        measTotal = 0L
        fps = 0.0
        crcBad = 0L
        resync = 0L
        lenientMeas = false
        lastError = ""
    }

    // ══════════════════════════════════════════════════════════════
    //  发送（BLE 分片按 MTU；SPP 整包）
    // ══════════════════════════════════════════════════════════════
    /** true means the whole command was admitted, not a peripheral acknowledgement. */
    private fun sendRaw(payload: ByteArray, expected: Long = connectionEpoch.current): Boolean {
        // SPP callers are the JavaScript bridge, reader and existing heartbeat thread,
        // never the BLE Handler. Snapshot before taking the lock so an old waiter
        // cannot write a replacement connection's OutputStream.
        if (linkType == "spp") {
            val output = sppOut
            return synchronized(sppWriteLock) {
                fun stillCurrent() = expected == connectionEpoch.current && linkType == "spp" &&
                    channelReady && output === sppOut
                if (!stillCurrent()) return@synchronized false
                if (output == null) {
                    lastError = "SPP 写通道未就绪"
                    return@synchronized false
                }
                try {
                    for (packet in bleTransportPackets(payload, mtu, false)) output.write(packet)
                    output.flush()
                    if (!stillCurrent()) false else {
                        lastSendInfo = "spp-sent:${payload.size}"
                        true
                    }
                } catch (e: Throwable) {
                    if (stillCurrent()) lastError = "SPP 写失败: ${e.message}"
                    false
                }
            }
        }
        return onBleThread {
            if (expected != connectionEpoch.current || !channelReady) {
                lastSendInfo = "no-link"
                false
            } else if (linkType == "ble") {
                val characteristic = writeChar
                if (characteristic == null) {
                    lastError = "写特征未就绪"
                    false
                } else {
                    val kind = if (writeType == BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE)
                        BleGattScheduler.Kind.WRITE_NO_RESPONSE else BleGattScheduler.Kind.WRITE_WITH_RESPONSE
                    val requests = bleTransportPackets(payload, mtu, true).map {
                        BleGattScheduler.Request(characteristic, kind, it)
                    }
                    val admitted = gattScheduler.enqueueBatch(expected, requests)
                    if (!admitted) {
                        lastError = "BLE 发送队列已满或链路失效，整条命令未入队"
                        lastSendInfo = "ble-rejected:${payload.size}"
                    }
                    admitted
                }
            } else {
                lastError = "没有链路"
                false
            }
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
        return sendRaw(b)
    }

    @JavascriptInterface
    fun protoListen(on: Boolean, type: Int): Boolean {
        if (linkType != "spp" && Looper.myLooper() != main.looper) return onBleThread { protoListen(on, type) }
        protoOn = on
        protoType = type
        val b = when {
            type == 1 && on -> CMD_PROTO_UFCS_ON
            type == 1 -> CMD_PROTO_UFCS_OFF
            on -> CMD_PROTO_PD_ON
            else -> CMD_PROTO_PD_OFF
        }
        return sendRaw(b.copyOf())
    }

    // ══════════════════════════════════════════════════════════════
    //  收 → 拆帧
    // ══════════════════════════════════════════════════════════════
    private fun onChunk(b: ByteArray, n: Int) {
        bytesIn += n
        lastNotifyCountAt = System.currentTimeMillis()
        synchronized(buf) {
            buf.write(b, 0, n)
            val a = buf.toByteArray()
            var off = 0
            while (a.size - off >= 4) {
                if ((a[off].toInt() and 0xFF) != 0x55) { off++; continue }
                /* ★ 帧布局（2026-12-09 真机确认，与官方 1.1.347 一致）：
                     a[off+0] = 0x55 同步头
                     a[off+1] = 总长（旧固件 27 / 新固件 33 / 实测蓝牙 34）
                     a[off+2] = 类型（0x20 = 测量，0x00 = 信息）
                   原来这里拿 a[off+1] 当类型用，等于把「长度」当「类型」——
                   蓝牙模块发 0x22(34) 就被当成 type=34 的未知帧，一律 CRC 失败丢掉，
                   所以表现是「握手成功、onNotify 狂刷、fps = 0」。 */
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
                val kind = if (cand.size > 2) cand[2].toInt() and 0xFF else -1
                /* ★ CRC 策略按官方 1.1.347 来（RykenBle.feed / emitFrame 实测）：
                     · 测量帧（kind=0x20）：固件不写 CRC，末尾 2 字节是数据本身。
                       官方 feed() 按 b[1] 切完直接 emitFrame，一个字节都不校验。
                       以前这里坚持验 CRC，结果每一帧都被判失败 —— 因为算法本身就不适用。
                     · 信息帧（kind=0x00）：有 CRC，位置在 [L-2, L-1]，官方覆盖前 24 字节
                       （crc16(f,0,24) 对比 f[24],f[25]）。校验不过只记诊断、仍照常处理，
                       因为握手要靠它，丢帧会让握手永远等不到。
                     · 其它 kind（协议/文本帧）：照旧验 CRC，不过就当噪声丢掉。 */
                val accept: Boolean = when (kind) {
                    0x20 -> { measCrcOk++; true }                       // 测量帧：长度对上就收
                    0x00 -> {                                           // 信息帧：验但不丢
                        if (cand.size >= 26) {
                            val want = ((cand[24].toInt() and 0xFF) shl 8) or (cand[25].toInt() and 0xFF)
                            val got = crc16(cand, 24)
                            if (got != want) { crcBad++; measCrcFail++ } else measCrcOk++
                        }
                        true
                    }
                    else -> crcOk(cand)
                }
                if (accept) {
                    emit(cand)
                    off += type
                    stallAt = 0L; stallOff = -1; stallBytes = 0; stallFirstAt = 0L
                } else {
                    crcBad++
                    off++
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
        /* ★ 2026-12-10（构建 187）：门控。原来不看 wantStream，停流后设备若还在推，
           onChunk 照拆、emit 照入队，队列涨到 6000 触发 thinQueue（而 thinQueue 有 bug），
           「停了比不停还费电」。这一行是 CCCD 写失败时的兜底。 */
        if (!wantStream) return
        val now = System.currentTimeMillis()
        synchronized(qLock) {
            if (queue.size >= qMax) {
                /* 抽稀加冷却：冷却期内只丢最老的一条，不遍历 6000 个元素 */
                if (now - lastThinAt > 500) { thinQueue(); lastThinAt = now }
                else while (queue.size >= qMax) queue.pollFirst() ?: break
            }
            queue.addLast(Frame(now, f))
        }
        /* 类型在 f[2]（f[1] 是总长）：0x20 = 测量，0x00 = 信息 */
        val kind = if (f.size > 2) f[2].toInt() and 0xFF else -1
        if (kind == 0x20) {
            measTotal++
            everMeas = true
            lastMeasAt = now
            sniffTemp(f)
        }
        if (kind == 0x00) handleInfoFrame(f)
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

    /* ★ 2026-12-10 修复（构建 187）：
       原实现是 `if (idx % 2 == 1) it.remove() else idx++` —— idx 只在「保留」时自增，
       于是帧 0 保留后 idx 变 1，帧 1 删除、idx 还是 1，帧 2 又删…… **第二帧往后全被删**。
       一次触发 = 6000 条砍成「第 0 帧 + 所有非测量帧」，是断崖式丢帧，不是均匀抽稀，
       用户看到的是曲线突然出现一段空白再接上。
       现在 i 无条件自增，跟「保留/删除」解耦，才是真正的留一半。
       另加 500ms 冷却：原来每来一帧就全遍历 6000 个元素（167fps 下每秒 100 万次迭代），
       抽稀本身成了主要开销。冷却期内只从头部丢最老的一条，不遍历。 */
    private var lastThinAt = 0L
    private fun thinQueue() {
        var i = 0
        val it = queue.iterator()
        while (it.hasNext()) {
            val f = it.next()
            if (f.data.size > 2 && (f.data[2].toInt() and 0xFF) == 0x20) {
                if (i % 2 == 1) it.remove()
                i++
            }
        }
        while (queue.size >= qMax) queue.pollFirst() ?: break
    }

    private fun trySn(f: ByteArray) {
        val i = syncIndex(f)
        if (i < 0 || f.size < i + 20) return
        val sn = f.copyOfRange(i + 16, i + 20)
        /* 全 0 SN 是无效值（未写入/未初始化），不能当 BCD "00000000" 有效，也不参与 SE 判定 */
        if (ModelRules.isAllZeroSn(sn, 0)) { productSn = ""; return }
        val s = String.format(Locale.US, "%02X%02X%02X%02X", sn[0], sn[1], sn[2], sn[3])
        if (s != "FFFFFFFF") productSn = s
        /* SE 的 SN 是 %08X 十六进制（含 A-F），X3/Pro 是 BCD → 非 BCD 即 SE。
           与 USB 侧同一判据；SE 优先级最高（压过温度判据）。 */
        if (s != "FFFFFFFF" && !ModelRules.isBcdSn(sn, 0) && modelName != "RKX3SE") {
            modelName = "RKX3SE"
            Log.i(TAG, "型号识别：SN=$s 非 BCD → RKX3SE")
        }
    }

    /**
     * 信息帧（0x1A）完整处理 —— 对齐官方 1.1.347 `onInfoFrame()`。
     *
     * 帧布局（同步头 i）：
     *   i+1  = 0x1A 帧类型      i+3  = status（0 正常 / 1 被占用）
     *   i+4..i+15  = MCU ID(12) i+16..i+19 = SN(4, BCD)
     *   i+20 = HW 版本          i+21 = SW 版本
     *   i+22..i+23 = check（设备算好的值，大端）
     *
     * 握手：用「下发的 INFO 时间」+ status + MCU + SN 自己算 CRC16，
     * 与设备返回值比对；命中（大端或小端）就按该字节序回 ready。
     * 两个都不中但帧 CRC 是对的 → 原样把设备的值回发（校验算法不一致兜底）。
     */
    private fun handleInfoFrame(f: ByteArray) {
        trySn(f)
        val i = syncIndex(f)
        if (i < 0 || f.size < i + 26) return
        if (f.size < i + 3 || (f[i + 2].toInt() and 0xFF) != 0x00) return

        val status = f[i + 3].toInt() and 0xFF
        val mcu = f.copyOfRange(i + 4, i + 16)
        val sn = f.copyOfRange(i + 16, i + 20)
        var hw = f[i + 20].toInt() and 0xFF
        var sw = f[i + 21].toInt() and 0xFF
        /* 版本字节疑似对调：HW 落在 1..99 且 SW 落在 100..254 时按对调显示（官方同逻辑） */
        if (sw in 1..99 && hw in 100..254) { val tmp = sw; sw = hw; hw = tmp }

        val devCheck = ((f[i + 22].toInt() and 0xFF) shl 8) or (f[i + 23].toInt() and 0xFF)
        mcuId = mcu.joinToString("") { String.format(Locale.US, "%02X", it.toInt() and 0xFF) }
        hwVer = hw
        fwVersion = if (sw in 1..0xFE) fmtVer(sw) else ""
        /* SE 专属 U1 固件占 V1.01–V1.19（除 V1.02）：描述符/SN 没定性时按当前帧刚解析出的
           版本号兜底。必须在 fwVersion 赋值之后，否则读的是上一帧/空值（1346 fallback 读旧值 bug）。
           只保留已确认范围，不再扩大版本段。 */
        if ((modelName.isEmpty() || modelName == "RKX3") && ModelRules.isSeFirmwareSegment(fwVersion)) {
            modelName = "RKX3SE"
            Log.i(TAG, "型号识别：固件 $fwVersion 落在 SE 专属段 → RKX3SE")
        }

        if (status == 1) {
            occupied = true
            handshakeDone = false
            startParam = null
            handshakeOk = false
            lastError = "设备已被占用（连接状态=1）"
            return
        }
        if (status != 0) {
            lastError = "未知连接状态=$status"
            return
        }

        /* 用最近两次下发 INFO 的时间各算一遍 check */
        val cands = ArrayList<ByteArray>(2)
        lastInfoTime?.let { cands.add(it) }
        prevInfoTime?.let { t -> if (cands.none { it.contentEquals(t) }) cands.add(t) }
        if (cands.isEmpty()) return          // INFO 还没发过，等下一轮

        var hit = -1
        var little = false
        for (t in cands) {
            val v = checkValue(status, mcu, sn, t)
            if (v == devCheck) { hit = v; little = false; break }
            if ((((v and 0xFF) shl 8) or (v shr 8)) == devCheck) { hit = v; little = true; break }
        }
        /* 都不中但帧 CRC 正确 → 原样回发设备的 check（官方「校验算法不一致」分支） */
        val frameCrcOk = if (f.size >= i + 26) {
            val want = ((f[i + 24].toInt() and 0xFF) shl 8) or (f[i + 25].toInt() and 0xFF)
            want == crc16(f.copyOfRange(i, i + 24), 24)
        } else false
        if (hit < 0) {
            if (frameCrcOk) { hit = devCheck; little = false } else {
                lastError = "握手校验失败"
                handshakeOk = false
                return
            }
        }

        /* 重复信息帧（check 与上次相同且已握手）→ 不重复回 ready */
        val sp = startParam
        if (handshakeDone && sp != null && sp.size >= 2) {
            val prev = ((sp[0].toInt() and 0xFF) shl 8) or (sp[1].toInt() and 0xFF)
            if (prev == hit) return
        }

        val expected = connectionEpoch.current
        if (!sendRaw(readyCmd(hit, little).copyOf(), expected) || expected != connectionEpoch.current) return
        occupied = false
        lastError = ""
        startParam = byteArrayOf((hit shr 8).toByte(), (hit and 0xFF).toByte())
        handshakeDone = true
        handshakeOk = true
        lastStartAt = System.currentTimeMillis()
        lastMeasAt = lastStartAt
        if (protoOn) sendRaw(if (protoType == 1) CMD_PROTO_UFCS_ON.copyOf() else CMD_PROTO_PD_ON.copyOf())
        Log.i(TAG, "握手成功 status=0 SN=$productSn HW=$hw SW=$sw check=${Integer.toHexString(hit)}" +
            (if (little) "(小端)" else ""))
    }

    /**
     * 型号识别：官方 1.1.347 `app.js:7278` 的判据原样搬过来 ——
     *   温度 10000（哨兵）→ RKX3；真实温度 → RKX3Pro；SN 非 BCD → RKX3SE。
     * 帧结构：0x55 0x1B/0x21/0x22 0x20 …，温度在同步头 +19..+20（大端 u16）。
     * 连拍 3 帧才定性，避免首帧还没刷新时误判；定了就不再改。
     */
    private fun sniffTemp(f: ByteArray) {
        if (modelName.isNotEmpty()) return
        val i = syncIndex(f)
        if (i < 0 || f.size < i + 21) return
        /* 真机确认：0x20 测量帧温度在同步头 +19..+20（大端 u16 摄氏度） */
        val t = ((f[i + 19].toInt() and 0xFF) shl 8) or (f[i + 20].toInt() and 0xFF)
        lastTemp = t
        if (t in 1..9999) {
            /* 真实摄氏度 → 有传感器 → Pro。连拍 3 帧确认，防首帧没刷新时误判。 */
            tempSamples++
            if (tempSamples >= 3) {
                modelName = "RKX3Pro"
                Log.i(TAG, "型号识别：temp=$t → RKX3Pro（$tempSamples 帧样本）")
            }
            return
        }
        if (t == 10000) {
            /* 哨兵值，X3 恒定上报 → 无传感器 → 普通 X3。这个值不会随机出现，一帧即定性。 */
            modelName = "RKX3"
            Log.i(TAG, "型号识别：temp=10000（无传感器哨兵）→ RKX3")
            return
        }
        /* t == 0：刚上电还没采到，先不计。但若连续 200 帧都是 0，
           说明这颗固件用 0 表示「无传感器」（而不是 10000），同样按 X3 处理。 */
        zeroSamples++
        if (zeroSamples >= 200) {
            modelName = "RKX3"
            Log.i(TAG, "型号识别：连续 200 帧 temp=0 → 无传感器 → RKX3")
        }
    }

    /** 定位同步头 0x55（PC 抓包帧在 1，Android 帧在 0），找不到返回 -1 */
    private fun syncIndex(b: ByteArray): Int {
        if (b.size >= 4 && (b[0].toInt() and 0xFF) == 0x55) return 0
        if (b.size >= 4 && (b[1].toInt() and 0xFF) == 0x55) return 1
        return -1
    }

    // ══════════════════════════════════════════════════════════════
    //  开流（2026-12-09 改为官方动态握手）
    //  1) 下发 INFO（带当前时间）
    //  2) 设备回 0x1A → 自己算 check → 回 ready → 设备才真正开流
    //  3) 握手完成后 1Hz KEEPALIVE；2.5s 没有测量帧补一次 ready
    //  INFO 最多重发 6 次（官方同策略），之后停手等重连，避免空刷链路
    // ══════════════════════════════════════════════════════════════
    @JavascriptInterface
    fun startStream(): Boolean {
        if (Looper.myLooper() != main.looper) return onBleThread { startStream() }
        /* ★ 前端只在 boot 时调一次 startStream，而服务发现/CCCD 订阅要 1~2 秒才完成。
           这里先记下「要开流」，等 channelReady 变真时自动补开，否则前端调完就再也
           不会来第二遍，界面会一直停在「已连接、无数据」。 */
        wantStream = true
        if (!channelReady) {
            if (linkType == "ble" && connected && servicesDiscovered &&
                !subscriptionsEnabled && subscriptionsPending == 0) rewriteCccd()
            lastError = if (connected) "等特征订阅完成" else "蓝牙还没连上"
            return true
        }
        if (running) return true
        running = true
        everMeas = false
        frameCount = 0
        fpsWindowStart = System.currentTimeMillis()
        hbThread?.interrupt()
        val streamEpoch = connectionEpoch.current
        val sppStream = linkType == "spp"
        val initialize = {
            if (streamEpoch == connectionEpoch.current && running && channelReady) {
                if (sendInfoCmd(streamEpoch)) lastStartAt = lastInfoAt
                lastKeepAt = 0L
            }
        }
        if (!sppStream) initialize()
        hbThread = Thread {
            try {
                if (sppStream) initialize()
                while (!Thread.currentThread().isInterrupted) {
                    val tick = {
                        if (streamEpoch != connectionEpoch.current || !running || !channelReady) false
                        else {
                            val now = System.currentTimeMillis()
                            if (now - lastKeepAt >= 1000) {
                                sendRaw(CMD_KEEPALIVE.copyOf(), streamEpoch)
                                lastKeepAt = now
                            }
                            if (handshakeDone && now - lastMeasAt >= 2500 && now - lastStartAt >= 800) {
                                startParam?.let { p ->
                                    val chk = ((p[0].toInt() and 0xFF) shl 8) or (p[1].toInt() and 0xFF)
                                    if (sendRaw(readyCmd(chk, false).copyOf(), streamEpoch)) lastStartAt = now
                                }
                            }
                            if (!handshakeDone && !occupied && now - lastInfoAt >= 700) {
                                if (infoAttempts < 6) sendInfoCmd(streamEpoch)
                            }
                            true
                        }
                    }
                    val active = if (sppStream) tick() else onBleThread(tick)
                    if (!active) break
                    Thread.sleep(100)
                }
            } catch (_: InterruptedException) {
            } catch (e: Throwable) {
                main.post {
                    if (streamEpoch == connectionEpoch.current) lastError = "握手线程异常: ${e.message}"
                }
            }
        }.apply { name = "ryken-ble-handshake"; isDaemon = true }
        hbThread?.start()
        startWatchdog()
        return true
    }

    /** 发一次带当前时间的 INFO；记录 lastInfoTime / prevInfoTime 供回包校验 */
    private fun sendInfoCmd(): Boolean = sendInfoCmd(connectionEpoch.current)

    private fun sendInfoCmd(expected: Long): Boolean {
        if (handshakeDone || occupied || expected != connectionEpoch.current) return false
        val t = nowTime()
        if (!sendRaw(infoCmd(t).copyOf(), expected) || expected != connectionEpoch.current) return false
        infoAttempts++
        lastInfoTime?.let { prevInfoTime = it }
        lastInfoTime = t
        lastInfoAt = System.currentTimeMillis()
        lastSendInfo = "info-queued#$infoAttempts ${hex(t)}"
        return true
    }

    /* ★ 2026-12-10（构建 187）重写：原来只有三行赋值，CCCD 从不写 0，
       连接优先级永远锁在 HIGH。结果「停止记录」之后射频照样每秒醒 67~89 次，
       CPU 照样拆帧入队 —— 用户以为停了就省电，实际耗电跟记录时一模一样。
       现在：① CCCD 写 0（真取消链路层订阅）② 优先级降 LOW_POWER ③ 清队列。 */
    @SuppressLint("MissingPermission")
    @JavascriptInterface
    fun stopStream(): Boolean {
        if (Looper.myLooper() != main.looper) return onBleThread { stopStream() }
        wantStream = false
        running = false
        hbThread?.interrupt()

        /* ① CCCD 写 0。取特征的方式与 rewriteCccd() 一致：遍历 g.services 找 notifyUuid，
              不用 getService(固定UUID)——服务列表要等 onServicesDiscovered 才刷新。 */
        try {
            val g = gatt
            val u = notifyUuid
            if (g != null && u != null) {
                var c: BluetoothGattCharacteristic? = null
                for (s in g.services ?: emptyList()) {
                    c = s.getCharacteristic(u)
                    if (c != null) break
                }
                if (c != null) {
                    g.setCharacteristicNotification(c, false)
                    val d = c.getDescriptor(CCCD_UUID)
                    if (d != null) {
                        @Suppress("DEPRECATION")
                        d.value = BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
                        /* 走已有的串行写队列，别并发写描述符（会 GATT_BUSY / 133） */
                        queueSubscriptions(listOf(d), false)
                    }
                }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "停流取消订阅失败: ${e.message}")
        }

        /* ② 射频降档：订阅取消了也顺手降，重开流时 startStream 会按档位重新提上去 */
        try {
            gatt?.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_LOW_POWER)
        } catch (_: Throwable) {}

        /* ③ 清队列，别把 6000 条 Frame 留在内存里 */
        synchronized(qLock) { queue.clear() }
        return true
    }

    /* ── 链路功耗档位（构建 187 新增）──────────────────────────────
       目的：把「记录速率」和「射频唤醒次数」解耦。
       设备侧采样率固件写死（≈166 帧/s），主机侧改不了；能改的是
       **连接间隔**（射频每秒醒多少次）和**软件降采样**（记多少点）。
       三档对应 Android 的 CONNECTION_PRIORITY_*：
         high     = 11.25~15ms → 67~89 次/s，延迟最低
         balanced = 30~50ms    → 20~33 次/s
         low      = 100~125ms  → 8~10 次/s，比 high 少 87%
       注意：降档只减射频唤醒，设备照样推，链路帧率不变；数据完整性不受影响，
       只是端到端延迟增加（low 档 +80~110ms）。 */
    @Volatile var linkMode = "auto"
        private set

    /* ★ 2026-12-10（构建 195）：这条按 decimMs 推导档位的路径已经停用 ——
       它和 JS 侧 autoLinkMode() 的承载表是两套映射（50SPS 在这里判 balanced，
       在 JS 那边判 low），界面显示和实际连接间隔对不上。
       现在 JS 一律解析成具体档位名走 setLinkMode()，原生只执行、不判断。
       这个函数保留是给旧版前端 / 真机调试脚本用的兼容口。 */
    @SuppressLint("MissingPermission")
    @JavascriptInterface
    fun tunePriority(decimMs: Int) {
        val mode = when {
            decimMs <= 0 -> "high"        // native：全收，保持最低延迟
            decimMs <= 20 -> "balanced"   // 50SPS / 100SPS
            else -> "low"                 // 10SPS / 1SPS
        }
        applyLinkMode(mode)
    }

    /** 前端手动指定档位："auto" / "high" / "balanced" / "low" */
    @SuppressLint("MissingPermission")
    @JavascriptInterface
    fun setLinkMode(mode: String): Boolean {
        applyLinkMode(mode)
        return true
    }

    /* 已经真正下发过的优先级，用来去重 —— 实测（构建 191）连点四档会掉线：
       Android 对同一条连接反复 requestConnectionPriority 会返回 false 甚至把链路
       打成 GATT_ERROR(133)，日志里表现为 mtu 掉回 23、计数归零、自动重连。
       两道闸：① 同档位不重复下发；② 两次下发至少隔 1200ms（系统建议 ≥1s）。 */
    private var lastPriority = -1
    private var lastPriorityAt = 0L

    @SuppressLint("MissingPermission")
    private fun applyLinkMode(mode: String) {
        if (Looper.myLooper() != main.looper) { onBleThread { applyLinkMode(mode) }; return }
        val m = if (mode == "auto") "auto" else mode
        linkMode = m
        if (m == "auto") return          // 兼容旧调用；新版前端不会传 auto 进来
        val p = when (m) {
            "high" -> BluetoothGatt.CONNECTION_PRIORITY_HIGH
            "balanced" -> BluetoothGatt.CONNECTION_PRIORITY_BALANCED
            "low" -> BluetoothGatt.CONNECTION_PRIORITY_LOW_POWER
            else -> return
        }
        val now = SystemClock.elapsedRealtime()
        if (p == lastPriority && now - lastPriorityAt < 5000) return
        if (now - lastPriorityAt < 1200) return
        val g = gatt ?: return
        try {
            val ok = g.requestConnectionPriority(p)
            if (ok) { lastPriority = p; lastPriorityAt = now }
            else Log.w(TAG, "优先级下发被拒（$m），保持原档")
        } catch (e: Throwable) {
            Log.w(TAG, "优先级切换失败: ${e.message}")
        }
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
            o.put("connecting", connecting)
            o.put("rawConnected", connected)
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
            o.put("handshake", if (handshakeOk) "ok" else if (occupied) "busy" else "pending")
            o.put("notifyMode", if (notifyMode == 2) "indicate" else "notify")
            o.put("lastSend", lastSendInfo)
            o.put("scanning", scanning)
            o.put("perm", hasPerms())
            o.put("btOn", adapter?.isEnabled == true)
            o.put("btSupported", adapter != null)
            o.put("productSn", productSn)
            o.put("fwVersion", fwVersion)
            o.put("mcuId", mcuId)
            o.put("hwVer", hwVer)
            o.put("name", deviceName)
            o.put("addr", deviceAddr)
            /* 型号：广播名分不出 X3 / X3 Pro，只有温度判据能分。
               还没收到 3 帧测量帧时给空串，前端保留「RKX3-BLE」不硬编型号。 */
            o.put("model", modelName)
            o.put("temp", lastTemp)
            val d = JSONObject()
            /* 品牌写法统一：型号定了给 "RK-X3" / "RK-X3 Pro"（与「关于」页、USB 侧一致）；
               还没收到测量帧就先用广播名，不硬编型号。 */
            d.put("productName", when (modelName) {
                "RKX3Pro" -> "RK-X3 Pro"
                "RKX3SE" -> "RK-X3 SE"
                "RKX3" -> "RK-X3"
                else -> deviceName
            })
            d.put("bleName", deviceName)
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

    /* ★ 2026-12-10（构建 187）修复：原来最后一行是 `adapter?.isEnabled == true` ——
       只要蓝牙开着就恒为 true，「有没有设备」这个判断等于没做。
       后果在 transport.js:246：`if (hasDevice) connect()` 的自动重连条件永远成立，
       用户点「断开」2.5 秒后又被连回来，看起来像「断开按钮不管用」。
       现在只认「记住的 MAC」或「扫描缓存里真有候选」这两条实据。 */
    private fun hasCandidate(): Boolean {
        if (deviceAddr.isNotEmpty()) return true
        if (scanCache.isNotEmpty()) return true
        return false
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

    /* ───────────── 首次连接配对码（与官方 1.1.347 同交互） ─────────────
       模块出厂是「免配对直连」，但部分模块/部分机型会要求系统配对（PIN）。
       官方做法：只扫到一台 RKX3 且没配对过 → 弹窗要配对码 → 发起 createBond
       → 900ms 后再 connectGatt。这里把这三个动作各开一个接口给前端。 */

    /** 读某台模块记住的配对码（没记过返回 "0000"，与官方默认值一致） */
    @JavascriptInterface
    fun blePin(addr: String): String =
        prefs()?.getString(K_PIN_PREFIX + addr.uppercase(), "")?.ifEmpty { "0000" } ?: "0000"

    /** 记住某台模块的配对码。addr 为空就存到 "pin_" 这个公共键上 */
    @JavascriptInterface
    fun bleSetPin(pin: String, addr: String) {
        val clean = pin.filter { it.isDigit() }.take(16).ifEmpty { "0000" }
        prefs()?.edit()?.putString(K_PIN_PREFIX + addr.uppercase(), clean)?.apply()
        Log.i(TAG, "记住配对码 addr=$addr pin=$clean")
    }

    /** 跳过这台（用户点了「稍后」）：记下来，同一台 10 分钟内不再弹 */
    @JavascriptInterface
    fun blePinSkip(addr: String) {
        prefs()?.edit()?.putString(K_PIN_PREFIX + "skip_" + addr.uppercase(),
            System.currentTimeMillis().toString())?.apply()
        Log.i(TAG, "用户跳过配对码 addr=$addr")
    }

    /** 这台是不是刚被「稍后」过（10 分钟内） */
    @JavascriptInterface
    fun blePinSkipped(addr: String): Boolean {
        val v = prefs()?.getString(K_PIN_PREFIX + "skip_" + addr.uppercase(), "") ?: ""
        val t = v.toLongOrNull() ?: return false
        return System.currentTimeMillis() - t < 10 * 60_000L
    }

    /**
     * 发起系统配对（createBond）。返回 true = 请求已发出（不代表配对成功），
     * 配对结果走 ACTION_BOND_STATE_CHANGED，主线不用等它 —— 官方也是发完就等 900ms 再连。
     */
    @JavascriptInterface
    fun bleBond(addr: String): Boolean {
        val ctx = appCtx ?: return false
        if (!hasPerms()) return false
        return try {
            val dev = adapter?.getRemoteDevice(addr) ?: return false
            if (dev.bondState == BluetoothDevice.BOND_BONDED) { Log.i(TAG, "已配对，跳过 createBond $addr"); return true }
            val ok = dev.createBond()
            Log.i(TAG, "createBond $addr → $ok")
            ok
        } catch (e: Exception) {
            Log.w(TAG, "createBond 异常: ${e.message}")
            false
        }
    }

    /** 这台是否已系统配对（前端据此决定要不要弹配对码窗） */
    @JavascriptInterface
    fun bleBonded(addr: String): Boolean {
        if (!hasPerms()) return false
        return try {
            adapter?.getRemoteDevice(addr)?.bondState == BluetoothDevice.BOND_BONDED
        } catch (e: Exception) { false }
    }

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
        o.put("cccPending", subscriptionsPending)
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
