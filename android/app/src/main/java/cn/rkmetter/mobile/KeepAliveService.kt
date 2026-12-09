package cn.rkmetter.mobile

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log

/**
 * 「记录态」前台服务：只在网页点「开始记录」后存在，停止记录立刻 stopService。
 *
 * ★ 2026-10-24 定稿（两轮调整的结果）：
 *  ① 撤掉常驻保活 —— 打开 App 不再起服务、不再有常驻通知、不再有常驻唤醒锁。以前那套
 *     「一启动就挂前台 + 永不释放的 PARTIAL_WAKE_LOCK」在 ColorOS 上既挡不住进程冻结，
 *     又在不记录时白烧电，用户明确否掉。
 *  ② 但「记录期间」必须护住：屏幕一灭 CPU 就进 suspend，USB 读线程停摆，那段时间的数据
 *     是物理丢失，回前台也补不回来。所以记录时起前台服务（一条「正在记录」通知）+ 持
 *     PARTIAL_WAKE_LOCK；停止记录 → stopService → 通知消失、锁释放。平时零占用。
 *
 * 服务的生命周期由 RykenBridge.setRecording() 驱动：on=true 起、on=false stopService。
 * 演示模式传的是 false（不读 USB，不需要通知也不需要锁）。
 */
class KeepAliveService : Service() {

    companion object {
        /** 服务是否活着：停止记录时用它判断要不要发 intent（没跑就别白起一次再停） */
        @Volatile var alive = false
    }

    /** 是否已经成功挂上前台通知：onStartCommand 会重复进来，不能每次都重走降级链 */
    private var published = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        alive = true
        publishNotification()
    }

    /**
     * 挂上前台通知。
     *
     * ★ 注意（2026-10-24）：App **不申请** POST_NOTIFICATIONS，所以 Android 13+ 上这条通知
     * 会被系统静默、用户看不到 —— 这是用户明确要的效果（别挂没用的通知）。服务本身照样
     * 算前台、进程优先级照样提升，`startForeground` 也不会因为没权限而抛异常。
     *
     * ⚠ 降级顺序改成 **dataSync 优先**：connectedDevice 要求「此刻已持有 USB 授权」，
     * 冷启动时必然没有 → 必抛 SecurityException。之前放在第一位等于每次都白抛一次异常，
     * 万一后面两档也失败就会 stopSelf，进而触发系统的
     * `ForegroundServiceDidNotStartInTimeException` 直接杀掉进程。
     */
    private fun publishNotification() {
        if (published) return
        val chId = "ryken_link"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(chId) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(chId, "功率表连接", NotificationManager.IMPORTANCE_LOW)
                        .apply { description = "保持与 RK-X3 功率表的 USB 通信" }
                )
            }
        }

        val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            Notification.Builder(this, chId) else
            @Suppress("DEPRECATION") Notification.Builder(this)

        val notif = b
            .setContentTitle("RK Metter 正在记录")
            .setContentText("与功率表保持通信中，返回 App 查看曲线")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setOngoing(true)
            .build()

        /* Android 14+ 要求 startForeground 必带类型（targetSdk 34 起不带类型直接抛）。
           顺序改成 **dataSync 优先**：它没有前置条件，正常机型一次就过。
           connectedDevice 要求「此刻已持有 USB 授权」，而服务是冷启动/开始记录时起的，
           那时往往还没授权 → 必抛 SecurityException。原来把它放第一位等于每次都白抛一次，
           三档全失败就 stopSelf，紧接着系统抛 ForegroundServiceDidNotStartInTimeException
           把进程杀掉（一加 Android 16 实测闪退）。
           顺序：dataSync → connectedDevice（有 USB 授权时更贴切）→ 裸调用（老系统兜底）。 */
        var fgType = "none"
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(1001, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                fgType = "dataSync"
            } else {
                startForeground(1001, notif)
                fgType = "legacy"
            }
        } catch (e: Exception) {
            Log.w("Ryken", "dataSync 前台失败: $e")
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(1001, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
                    fgType = "connectedDevice"
                } else {
                    startForeground(1001, notif)
                    fgType = "legacy"
                }
            } catch (e2: Exception) {
                Log.w("Ryken", "connectedDevice 前台也失败: $e2")
                try { startForeground(1001, notif); fgType = "plain" } catch (e3: Exception) {
                    Log.w("Ryken", "前台服务彻底失败: $e3")
                    stopSelf()
                }
            }
        }
        if (fgType != "none") published = true
        try { RykenUsb.addSysEvent("前台服务: $fgType") } catch (_: Exception) {}
    }

    /** 记录态服务：被系统杀掉就杀掉，不自动拉起（重新打开 App 时按正常流程重连） */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        /* ⚠ 先确保 startForeground 已被调用：系统从 startForegroundService 起只给 5 秒，
           超时直接抛 ForegroundServiceDidNotStartInTimeException 杀进程。停止记录也走这里
           （见 RykenBridge.setRecording），所以必须先挂通知、再决定停不停自己。 */
        publishNotification()
        val recording = intent?.getBooleanExtra("recording", false) ?: false
        if (recording) {
            setRecordingLock(true)
        } else if (intent != null) {
            // 停止记录：放锁 + 撤服务（此时 startForeground 已经调过，安全）
            setRecordingLock(false)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    /* ══════ 记录期间的 CPU 唤醒锁 ══════
       ★ 2026-10-24：常驻唤醒锁已经撤掉（不记录也耗电、且挡不住进程冻结），但**记录中**必须
       有它 —— 屏幕一灭 CPU 就进 suspend，USB 读线程随之停摆，那段时间的数据是物理丢失，
       回到前台也补不回来（用户实测：切后台有提示，息屏是真丢）。
       只在这一段持有：网页点「开始记录」→ acquire，「停止记录」→ release。
       6 小时上限纯属防泄漏兜底（漏了 release 也不会永远耗电）。 */
    private var recLock: PowerManager.WakeLock? = null

    /** 锁守卫：每 30s 对一次「网页是否还在记录」，兼管两件事 ——
     *  ① 停止记录的下发被系统拦掉时自行释放（防锁泄漏耗电）；
     *  ② `acquire(6h)` 到点会自动放锁，记录还在继续时负责续期（否则长记录会静默断）。 */
    private val guard = Handler(Looper.getMainLooper())
    private val guardTask = object : Runnable {
        override fun run() {
            try {
                if (!RykenUsb.isRecordingActive) {
                    if (recLock?.isHeld == true) {
                        recLock?.release()
                        RykenUsb.addSysEvent("记录唤醒锁: 守卫释放（已停止记录）")
                    }
                    return
                }
                if (recLock?.isHeld != true) {
                    recLock?.acquire(6 * 60 * 60 * 1000L)
                    RykenUsb.addSysEvent("记录唤醒锁: 续期")
                }
                guard.postDelayed(this, 30_000)
            } catch (_: Exception) {}
        }
    }

    private fun setRecordingLock(on: Boolean) {
        try {
            if (on) {
                if (recLock == null) {
                    recLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
                        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ryken:rec")
                        .apply { setReferenceCounted(false) }
                }
                if (recLock?.isHeld != true) {
                    recLock?.acquire(6 * 60 * 60 * 1000L)
                    try { RykenUsb.addSysEvent("记录唤醒锁: 已持有（息屏不断）") } catch (_: Exception) {}
                    guard.removeCallbacks(guardTask)
                    guard.postDelayed(guardTask, 30_000)
                }
            } else {
                if (recLock?.isHeld == true) {
                    recLock?.release()
                    try { RykenUsb.addSysEvent("记录唤醒锁: 已释放") } catch (_: Exception) {}
                }
                guard.removeCallbacks(guardTask)
            }
        } catch (e: Exception) {
            Log.w("Ryken", "记录唤醒锁切换失败: $e")
        }
    }

    override fun onDestroy() {
        alive = false
        guard.removeCallbacks(guardTask)
        try { if (recLock?.isHeld == true) recLock?.release() } catch (_: Exception) {}
        recLock = null
        super.onDestroy()
    }
}
