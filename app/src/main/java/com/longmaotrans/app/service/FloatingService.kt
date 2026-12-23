package com.longmaotrans.app.service

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.RectF
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.longmaotrans.app.App
import com.longmaotrans.app.MainActivity
import com.longmaotrans.app.R
import com.longmaotrans.app.capture.ProbePlanner
import com.longmaotrans.app.capture.RectI
import com.longmaotrans.app.capture.ProbeSampler
import com.longmaotrans.app.capture.ScreenCapturer
import com.longmaotrans.app.core.AppLog
import com.longmaotrans.app.core.DisplayStyle
import com.longmaotrans.app.core.ModelStore
import com.longmaotrans.app.core.SettingsStore
import com.longmaotrans.app.core.TriggerMode
import com.longmaotrans.app.core.WorkMode
import com.longmaotrans.app.engine.Languages
import com.longmaotrans.app.engine.OcrEngine
import com.longmaotrans.app.engine.TranslationValidator
import com.longmaotrans.app.engine.VoxEngine
import com.longmaotrans.app.overlay.FloatingBallView
import com.longmaotrans.app.overlay.FloatingMenuView
import com.longmaotrans.app.overlay.OverlayController
import com.longmaotrans.app.overlay.PreparedOverlay
import com.longmaotrans.app.overlay.RenderItem
import com.longmaotrans.app.overlay.TranslationRenderer
import com.longmaotrans.app.pipeline.DisplayBlock
import com.longmaotrans.app.pipeline.PipelineResult
import com.longmaotrans.app.pipeline.ScreenPipeline
import com.longmaotrans.app.pipeline.TextUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors
import kotlin.math.max

/**
 * 悬浮翻译前台服务（mediaProjection）：
 * - 悬浮球 + 原位译文层 / 悬浮卡片 / 长按菜单 / 框选区域
 * - 手动模式：点击悬浮球 → 隐藏自家悬浮窗 → 抓帧 → OCR → VoxNexus 翻译 → 渲染
 * - 自动模式：画面停稳后自动识别；译文底板带针孔探针，无闪烁检测被遮挡处的画面变化
 */
class FloatingService : Service(), ScreenCapturer.Listener, OverlayController.BallListener, OverlayController.CardListener {

    companion object {
        const val ACTION_START = "com.longmaotrans.app.action.START_FLOATING"
        const val ACTION_STOP = "com.longmaotrans.app.action.STOP_FLOATING"
        const val ACTION_TOGGLE_AUTO = "com.longmaotrans.app.action.TOGGLE_AUTO"
        const val ACTION_TOGGLE_DISPLAY = "com.longmaotrans.app.action.TOGGLE_DISPLAY"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val NOTIF_ID = 0x10A1

        @Volatile
        var isRunning: Boolean = false
            private set
    }

    private val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())

    // 流水线/自动循环专用后台线程：降低线程优先级，避免与游戏渲染抢大核导致掉帧
    private val bgExecutor = Executors.newFixedThreadPool(3) { r ->
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            r.run()
        }, "longmao-bg").apply { isDaemon = true }
    }
    private val bgDispatcher = bgExecutor.asCoroutineDispatcher()
    private lateinit var settings: SettingsStore
    private var overlay: OverlayController? = null
    private var capturer: ScreenCapturer? = null
    private var projection: MediaProjection? = null
    private var started = false
    private var notifText = ""
    @Volatile
    private var prewarmDone = false
    private var screenOffPaused = false
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> handleScreenOff()
                Intent.ACTION_SCREEN_ON -> handleScreenOn()
            }
        }
    }

    private val ocrInitLock = Any()

    // 翻译任务状态
    private var pipelineJob: Job? = null
    private var autoJob: Job? = null

    @Volatile
    private var processing = false

    @Volatile
    private var autoActive = false

    @Volatile
    private var generation = 0L

    private var lastBlocks: List<DisplayBlock> = emptyList()
    private var lastOcrText: String = ""

    // 自动模式状态
    private val autoStateLock = Any()
    private var cachedProbes: IntArray = IntArray(0)
    private var probeKey: String = ""
    private var lastVals: IntArray? = null
    private var baselineVals: IntArray? = null
    // 自动模式：打字机门控 / 强制重读 / 无文字帧记忆 / 交付层去重
    private var autoPendingText: String = ""
    private var autoPendingSince: Long = 0L
    private var autoForceReadAt: Long = 0L
    private var autoNoTextHash: Long = 0L
    private var autoTriggerVals: IntArray? = null
    private var autoAnchorVals: IntArray? = null
    private var cachedHoleProbes: Int = 0
    @Volatile
    private var lastRenderSig: Long = 0L
    private var lastChangeAt: Long = 0L
    private var changeSeqStart: Long = 0L

    @Volatile
    private var needBaseline = false

    @Volatile
    private var pendingBaseline = false

    @Volatile
    private var autoGraceUntil = 0L

    // ---------------- 生命周期 ----------------

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        settings = SettingsStore(this)
    }

    /** 与其他大型应用同开、系统内存紧张时：后台线程释放干净帧缓存与空闲翻译 worker，避免阻塞主线程。 */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            try {
                bgExecutor.execute {
                    try {
                        capturer?.trimCache()
                    } catch (_: Throwable) {
                    }
                    VoxEngine.trimMemory()
                    AppLog.i("onTrimMemory level=$level: trimmed frame cache and idle workers")
                }
            } catch (_: Throwable) {
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelfSafely()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_AUTO -> {
                if (started) mainHandler.post { onNotifToggleAuto() }
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_DISPLAY -> {
                if (started) mainHandler.post { onNotifToggleDisplay() }
                return START_NOT_STICKY
            }
            ACTION_START -> {
                if (started) return START_NOT_STICKY
                // 必须先完成 startForeground（RESULT_OK == -1，不能被当作缺省哨兵），否则系统会判 FGS 超时崩溃
                startAsForeground("正在启动…")
                val hasCode = intent.hasExtra(EXTRA_RESULT_CODE)
                val code = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                @Suppress("DEPRECATION")
                val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                AppLog.i("START code=$code hasCode=$hasCode data=${data != null}")
                if (!hasCode || data == null) {
                    AppLog.w("START missing consent extras, abort")
                    stopSelfSafely()
                    return START_NOT_STICKY
                }
                settings = SettingsStore(this)
                if (!initSession(code, data)) {
                    stopSelfSafely()
                    return START_NOT_STICKY
                }
                return START_NOT_STICKY
            }
            else -> {
                stopSelfSafely()
                return START_NOT_STICKY
            }
        }
    }

    private fun initSession(code: Int, data: Intent): Boolean {
        prewarmDone = false
        if (!ModelStore.isReady(this)) {
            toast("请先在 App 中导入离线模型包")
            return false
        }
        if (!Settings.canDrawOverlays(this)) {
            toast("需要悬浮窗权限，请重新开启")
            return false
        }
        val mp = try {
            getSystemService(MediaProjectionManager::class.java).getMediaProjection(code, data)
        } catch (t: Throwable) {
            AppLog.e("getMediaProjection failed", t)
            null
        }
        if (mp == null) {
            toast("录屏授权无效，请重试")
            return false
        }
        projection = mp
        val ov = OverlayController(this, settings)
        ov.cardListener = this
        overlay = ov
        ov.showBall(this)
        val cap = ScreenCapturer(this)
        capturer = cap
        try {
            cap.start(mp, this)
        } catch (t: Throwable) {
            AppLog.e("capturer start failed", t)
            toast("屏幕采集启动失败：${t.message}")
            return false
        }
        started = true
        isRunning = true
        try {
            java.io.File(filesDir, "run.marker").writeText("started=${System.currentTimeMillis()}\n")
        } catch (_: Throwable) {
        }
        AppLog.i("FloatingService started ${cap.frameWidth}x${cap.frameHeight}")
        if (settings.triggerMode == TriggerMode.AUTO) {
            // 刚开启时留出切换应用到游戏/漫画的时间，避免误翻桌面或本应用界面
            startAutoLoop(graceMs = 2400)
        } else {
            notifyStatus()
        }
        mainScope.launch(bgDispatcher) { prewarmEngines() }
        try {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
            }
            registerReceiver(screenReceiver, filter)
        } catch (_: Throwable) {
        }
        return true
    }

    override fun onDestroy() {
        AppLog.i("FloatingService destroyed")
        started = false
        isRunning = false
        autoActive = false
        try {
            java.io.File(filesDir, "run.marker").delete()
        } catch (_: Throwable) {
        }
        try {
            unregisterReceiver(screenReceiver)
        } catch (_: Throwable) {
        }
        generation++
        autoJob?.cancel()
        autoJob = null
        pipelineJob?.cancel()
        pipelineJob = null
        try {
            overlay?.destroy()
        } catch (_: Throwable) {
        }
        overlay = null
        try {
            capturer?.stop()
        } catch (_: Throwable) {
        }
        capturer = null
        projection = null
        mainScope.cancel()
        try {
            bgDispatcher.close()
        } catch (_: Throwable) {
        }
        try {
            bgExecutor.shutdownNow()
        } catch (_: Throwable) {
        }
        try {
            VoxEngine.shutdown()
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }

    private fun stopSelfSafely() {
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {
        }
        stopSelf()
    }

    // ---------------- 通知 ----------------

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, FloatingService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val toggleAuto = PendingIntent.getService(
            this, 2,
            Intent(this, FloatingService::class.java).setAction(ACTION_TOGGLE_AUTO),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val toggleDisplay = PendingIntent.getService(
            this, 3,
            Intent(this, FloatingService::class.java).setAction(ACTION_TOGGLE_DISPLAY),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val autoLabel = if (settings.triggerMode == TriggerMode.AUTO) {
            if (autoActive) "暂停自动" else "继续自动"
        } else "翻译一次"
        val displayLabel = if (settings.displayStyle == DisplayStyle.CARD) "用原位" else "用卡片"
        return NotificationCompat.Builder(this, App.CHANNEL_FLOATING)
            .setSmallIcon(R.drawable.ic_stat_translate)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(open)
            .addAction(0, autoLabel, toggleAuto)
            .addAction(0, displayLabel, toggleDisplay)
            .addAction(0, getString(R.string.notif_stop), stop)
            .build()
    }

    private fun statusLine(prefix: String? = null): String {
        val trigger = when {
            settings.triggerMode != TriggerMode.AUTO -> "手动"
            autoActive -> "自动识别中"
            else -> "自动已暂停"
        }
        val mode = if (settings.workMode == WorkMode.MANGA) "漫画" else "游戏"
        val disp = if (settings.displayStyle == DisplayStyle.CARD) "卡片" else "原位"
        val sb = StringBuilder()
        if (!prefix.isNullOrBlank()) sb.append(prefix).append(" · ")
        sb.append(trigger).append(" · ").append(mode).append(" · ").append(disp)
        if (!prewarmDone) sb.append(" · 预热中…")
        return sb.toString()
    }

    private fun notifyStatus(prefix: String? = null) {
        updateNotification(statusLine(prefix))
    }

    private fun onNotifToggleAuto() {
        if (settings.triggerMode == TriggerMode.AUTO) {
            setAutoActive(!autoActive, feedback = true)
        } else {
            triggerTranslation(auto = false)
        }
        notifyStatus()
    }

    private fun onNotifToggleDisplay() {
        val next = if (settings.displayStyle == DisplayStyle.OVERLAY) DisplayStyle.CARD else DisplayStyle.OVERLAY
        menuCallbacks.onDisplayChanged(next)
    }

    private fun startAsForeground(text: String) {
        notifText = text
        ServiceCompat.startForeground(
            this, NOTIF_ID, buildNotification(text),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        )
    }

    private fun updateNotification(text: String) {
        if (text == notifText) return
        notifText = text
        try {
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text))
        } catch (_: Throwable) {
        }
    }

    private fun toast(msg: String) {
        mainHandler.post {
            val ov = overlay
            if (ov != null) {
                ov.showHint(msg)
            } else {
                try {
                    Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show()
                } catch (_: Throwable) {
                }
            }
        }
    }

    /** 统一更新悬浮球状态：自动模式运行=绿点，自动模式暂停=琥珀暂停标。 */
    private fun updateBall(state: FloatingBallView.State) {
        mainHandler.post {
            overlay?.updateBall(
                state,
                autoActive,
                settings.triggerMode == TriggerMode.AUTO && !autoActive
            )
        }
    }

    // ---------------- 引擎 ----------------

    private fun ensureOcrReady(): String? {
        if (OcrEngine.isReady) return null
        synchronized(ocrInitLock) {
            if (OcrEngine.isReady) return null
            val det = ModelStore.ocrDet(this)
            val rec = ModelStore.ocrRec(this)
            val dict = ModelStore.ocrDict(this)
            val cls = ModelStore.ocrCls(this)
            if (!det.isFile || !rec.isFile || !dict.isFile) return "OCR 模型文件缺失"
            val threads = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4)
            val err = OcrEngine.init(
                det.absolutePath, rec.absolutePath, dict.absolutePath,
                if (cls.isFile) cls.absolutePath else null, threads
            )
            return if (err.isEmpty()) null else err
        }
    }

    private fun prewarmEngines() {
        try {
            ensureOcrReady()
            val model = ModelStore.translationModel(this) ?: return
            VoxEngine.configure(applicationContext, model)
            val srcSetting = settings.sourceLang
            val tgt = settings.targetLang
            val src = if (srcSetting == Languages.AUTO) {
                val last = settings.lastSourceLang
                when {
                    last.isNotEmpty() && !Languages.isSameLanguage(last, tgt) -> last
                    settings.workMode == WorkMode.MANGA -> "ja"
                    else -> "en"
                }
            } else srcSetting
            if (Languages.voxCode(src) != Languages.voxCode(tgt)) {
                VoxEngine.prewarm(src, tgt)
            }
            AppLog.i("engines prewarmed src=$src tgt=$tgt")
            prewarmDone = true
            notifyStatus()
        } catch (t: Throwable) {
            AppLog.w("prewarm failed: ${t.message}")
        }
    }

    // ---------------- 悬浮球交互 ----------------

    override fun onBallTap() {
        val ov = overlay ?: return
        if (ov.isMenuShowing() || ov.isRegionPickerShowing()) return
        if (settings.triggerMode == TriggerMode.AUTO) {
            setAutoActive(!autoActive, feedback = true)
        } else {
            triggerTranslation(auto = false)
        }
    }

    override fun onBallLongPress() {
        val ov = overlay ?: return
        if (ov.isRegionPickerShowing()) return
        if (ov.isMenuShowing()) {
            ov.hideMenu()
            return
        }
        ov.showMenu(FloatingMenuView(this, settings, menuCallbacks, hasTranslation = ov.hasTranslation()))
    }

    override fun onCardDismissed() {
        lastOcrText = ""
        pendingBaseline = true
        needBaseline = true
    }

    private val menuCallbacks = object : FloatingMenuView.Callbacks {
        override fun onClose() {
            overlay?.hideMenu()
        }

        override fun onTriggerChanged(mode: TriggerMode) {
            settings.triggerMode = mode
            overlay?.hideMenu()
            if (mode == TriggerMode.AUTO) {
                // 已有译文时用带针孔的样式重绘，以便自动模式检测被遮挡处的画面变化
                if (lastBlocks.isNotEmpty() && overlay?.hasTranslation() == true) {
                    val blocks = lastBlocks
                    val m = settings.workMode
                    val showOriginal = settings.showOriginal
                    val fontSp = settings.fontSizeMode.sp
                    val minSp = settings.minTextSp
                    val style = settings.displayStyle
                    mainScope.launch(bgDispatcher) {
                        if (style == DisplayStyle.CARD) {
                            showCardAsync(blocks, m, showOriginal, fontSp, true, null)
                        } else {
                            renderItemsAsync(blocks.map { RenderItem.Translated(it) }, m, showOriginal, fontSp, minSp, null, true)
                        }
                    }
                }
                setAutoActive(true, feedback = true)
            } else {
                stopAutoLoop()
                notifyStatus()
                toast("已切换为手动模式")
            }
        }

        override fun onWorkModeChanged(mode: WorkMode) {
            overlay?.hideMenu()
            if (settings.workMode != mode) {
                settings.workMode = mode
                lastOcrText = ""
                overlay?.clearTranslation()
                resetAutoState()
                if (settings.triggerMode == TriggerMode.AUTO && autoActive) {
                    // 重置后稳定即触发一次
                }
            }
            notifyStatus()
            toast(if (mode == WorkMode.GAME) "已切换为游戏模式" else "已切换为漫画阅读模式")
        }

        override fun onDisplayChanged(style: DisplayStyle) {
            settings.displayStyle = style
            overlay?.hideMenu()
            if (lastBlocks.isNotEmpty() && overlay?.hasTranslation() == true) {
                val blocks = lastBlocks
                val mode = settings.workMode
                val showOriginal = settings.showOriginal
                val fontSp = settings.fontSizeMode.sp
                val minSp = settings.minTextSp
                val pinholes = settings.triggerMode == TriggerMode.AUTO
                mainScope.launch(bgDispatcher) {
                    if (style == DisplayStyle.CARD) {
                        showCardAsync(blocks, mode, showOriginal, fontSp, pinholes, null)
                    } else {
                        renderItemsAsync(blocks.map { RenderItem.Translated(it) }, mode, showOriginal, fontSp, minSp, null, pinholes)
                    }
                }
                pendingBaseline = true
                needBaseline = true
            }
            notifyStatus()
            toast(if (style == DisplayStyle.OVERLAY) "译文显示：原位覆盖" else "译文显示：悬浮卡片")
        }

        override fun onTranslateNow() {
            overlay?.hideMenu()
            triggerTranslation(auto = false)
        }

        override fun onPickRegion() {
            overlay?.hideMenu()
            overlay?.showRegionPicker(
                settings.regionNorm,
                onDone = { norm ->
                    settings.regionNorm = norm
                    lastOcrText = ""
                    overlay?.clearTranslation()
                    resetAutoState()
                    toast(if (norm == null) "识别区域：全屏" else "已设置识别区域")
                },
                onCancel = { }
            )
        }

        override fun onClearRegion() {
            overlay?.hideMenu()
            settings.regionNorm = null
            lastOcrText = ""
            overlay?.clearTranslation()
            resetAutoState()
            toast("识别区域：全屏")
        }

        override fun onHideTranslation() {
            overlay?.hideMenu()
            overlay?.clearTranslation()
            lastOcrText = ""
            pendingBaseline = true
            needBaseline = true
            toast("已隐藏译文")
        }

        override fun onOpenSettings() {
            overlay?.hideMenu()
            try {
                startActivity(
                    Intent(this@FloatingService, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                )
            } catch (_: Throwable) {
            }
        }

        override fun onExit() {
            overlay?.hideMenu()
            stopSelfSafely()
        }
    }

    // ---------------- 自动模式 ----------------

    /** 息屏时暂停自动翻译省电；亮屏后按用户意图恢复。 */
    private fun handleScreenOff() {
        if (settings.triggerMode == TriggerMode.AUTO && autoActive) {
            screenOffPaused = true
            stopAutoLoop()
            notifyStatus("息屏暂停")
        }
    }

    private fun handleScreenOn() {
        if (!screenOffPaused) return
        screenOffPaused = false
        if (settings.triggerMode == TriggerMode.AUTO && !autoActive) {
            startAutoLoop()
        }
    }

    private fun setAutoActive(active: Boolean, feedback: Boolean) {
        if (active) {
            startAutoLoop()
            if (feedback) toast("自动翻译已开启")
        } else {
            stopAutoLoop()
            notifyStatus("已暂停")
            if (feedback) toast("自动翻译已暂停，点悬浮球继续")
        }
    }

    private fun startAutoLoop(graceMs: Long = 0L) {
        if (autoJob?.isActive == true) return
        autoActive = true
        autoGraceUntil = SystemClock.uptimeMillis() + graceMs
        resetAutoState()
        updateBall(FloatingBallView.State.IDLE)
        notifyStatus()
        autoJob = mainScope.launch(bgDispatcher) { autoLoop() }
    }

    private fun stopAutoLoop() {
        autoActive = false
        synchronized(autoStateLock) {
            autoPendingText = ""
            autoPendingSince = 0L
            autoForceReadAt = 0L
        }
        autoJob?.cancel()
        autoJob = null
        updateBall(FloatingBallView.State.IDLE)
    }

    private fun resetAutoState() {
        synchronized(autoStateLock) {
            cachedProbes = IntArray(0)
            cachedHoleProbes = 0
            probeKey = ""
            lastVals = null
            baselineVals = null
            lastChangeAt = SystemClock.uptimeMillis()
            changeSeqStart = 0L
            needBaseline = false
            pendingBaseline = false
            autoPendingText = ""
            autoPendingSince = 0L
            autoForceReadAt = 0L
            autoNoTextHash = 0L
            autoTriggerVals = null
            autoAnchorVals = null
            lastRenderSig = 0L
        }
    }

    private fun computeRoi(frameW: Int, frameH: Int): RectI {
        val norm = settings.regionNorm ?: return RectI(0, 0, frameW, frameH)
        val l = (norm.left * frameW).toInt().coerceIn(0, frameW - 1)
        val t = (norm.top * frameH).toInt().coerceIn(0, frameH - 1)
        val r = (norm.right * frameW).toInt().coerceIn(l + 1, frameW)
        val b = (norm.bottom * frameH).toInt().coerceIn(t + 1, frameH)
        return RectI(l, t, r, b)
    }

    private fun ensureProbes(frameW: Int, frameH: Int, roi: RectI, rects: List<RectI>, holes: IntArray): IntArray {
        synchronized(autoStateLock) {
            var hash = 17
            for (r in rects) {
                hash = 31 * hash + r.left
                hash = 31 * hash + r.top
                hash = 31 * hash + r.right
                hash = 31 * hash + r.bottom
            }
            for (h in holes) hash = 31 * hash + h
            val key = buildString {
                append(frameW).append('x').append(frameH).append('|')
                append(roi.left).append(',').append(roi.top).append(',').append(roi.right).append(',').append(roi.bottom).append('|')
                append(rects.size).append('|').append(holes.size).append('|').append(hash)
            }
            if (key == probeKey && cachedProbes.isNotEmpty()) return cachedProbes
            val probes = ProbePlanner.build(frameW, frameH, roi, rects, holes)
            probeKey = key
            cachedProbes = probes
            cachedHoleProbes = ProbePlanner.holeProbeCount(holes.size)
            AppLog.i("auto probes rebuilt n=${probes.size / 2} holes=$cachedHoleProbes rects=${rects.size}")
            lastVals = null
            baselineVals = null
            autoTriggerVals = null
            autoAnchorVals = null
            needBaseline = pendingBaseline
            pendingBaseline = false
            lastChangeAt = SystemClock.uptimeMillis()
            changeSeqStart = 0L
            return probes
        }
    }

    private suspend fun autoLoop() {
        resetAutoState()
        var idlePolls = 0
        while (currentCoroutineContext().isActive && autoActive) {
            try {
                // 连续无新帧（静止画面）时退避到 260ms 省电；有新帧立即回到 120ms
                delay(if (idlePolls >= 3) 260L else 120L)
                if (!autoActive || processing) continue
                // 打字机门控挂起时按计划强制重读 OCR，不依赖探针变化
                val forceAt = synchronized(autoStateLock) { autoForceReadAt }
                if (forceAt > 0L) {
                    if (SystemClock.uptimeMillis() >= forceAt) {
                        synchronized(autoStateLock) { autoForceReadAt = 0L }
                        triggerTranslation(auto = true)
                    }
                    continue
                }
                val ov = overlay ?: break
                val cap = capturer ?: break
                if (ov.isMenuShowing() || ov.isRegionPickerShowing()) continue
                val frameW = cap.frameWidth
                val frameH = cap.frameHeight
                if (frameW <= 0 || frameH <= 0) continue
                val roi = computeRoi(frameW, frameH)
                val rects = ov.overlayRects()
                val holes = ov.holePoints()
                val probes = ensureProbes(frameW, frameH, roi, rects, holes)
                if (probes.isEmpty()) continue
                val img = cap.acquireLatestImageOrNull()
                if (img == null) {
                    idlePolls++
                    // 静止画面不再产生新帧时，用上次采样值继续做停稳判定，否则首次自动翻译永远不会触发
                    val prevVals = synchronized(autoStateLock) { lastVals }
                    if (prevVals != null && prevVals.size == probes.size) {
                        if (onAutoSample(prevVals, probes.size / 2)) {
                            synchronized(autoStateLock) { autoTriggerVals = prevVals.copyOf() }
                            triggerTranslation(auto = true)
                        }
                    }
                    continue
                }
                idlePolls = 0
                val vals = try {
                    ProbeSampler.sample(img, probes)
                } finally {
                    try {
                        img.close()
                    } catch (_: Throwable) {
                    }
                }
                val trigger = onAutoSample(vals, probes.size / 2)
                if (trigger) {
                    synchronized(autoStateLock) { autoTriggerVals = vals.copyOf() }
                    triggerTranslation(auto = true)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                // 单次采样异常不应让自动循环静默退出
                AppLog.e("autoLoop error", t)
                idlePolls++
                if (t is OutOfMemoryError) {
                    try {
                        capturer?.trimCache()
                    } catch (_: Throwable) {
                    }
                    VoxEngine.trimMemory()
                }
            }
        }
    }

    /** 返回 true 表示画面已停稳且与基线不同，应触发翻译。 */
    private fun onAutoSample(vals: IntArray, n: Int): Boolean {
        if (n <= 0) return false
        synchronized(autoStateLock) {
            val now = SystemClock.uptimeMillis()
            if (now < autoGraceUntil) {
                lastVals = vals
                autoAnchorVals = vals
                lastChangeAt = now
                changeSeqStart = 0L
                return false
            }
            if (needBaseline) {
                baselineVals = vals
                lastVals = vals
                autoAnchorVals = vals
                lastChangeAt = now
                changeSeqStart = 0L
                needBaseline = false
                pendingBaseline = false
                return false
            }
            val prev = lastVals
            if (prev == null || prev.size != vals.size) {
                lastVals = vals
                autoAnchorVals = vals
                lastChangeAt = now
                changeSeqStart = 0L
                return false
            }
            val holeCount = cachedHoleProbes.coerceAtMost(n)
            val holeStart = n - holeCount
            val changedPrev = ProbePlanner.changedCount(vals, prev)
            val changedPrevHoles = if (holeCount > 0) ProbePlanner.changedCountRange(vals, prev, holeStart) else 0
            // 动态锚点比较：慢速滚动/渐变的帧间差异很小，与锚点累计比较可触发；
            // 判定变化后立即把锚点刷新到当前帧，否则静态新画面会永远被当成“仍在变化”而无法停稳
            val anchor = autoAnchorVals
            val hasAnchor = anchor != null && anchor.size == vals.size
            val changedAnchor = if (hasAnchor) ProbePlanner.changedCount(vals, anchor!!) else 0
            val changedAnchorHoles = if (holeCount > 0 && hasAnchor) {
                ProbePlanner.changedCountRange(vals, anchor!!, holeStart)
            } else 0
            val changedCount = max(changedPrev, changedAnchor)
            val holeChanges = max(changedPrevHoles, changedAnchorHoles)
            val changeThreshold = max(10, (n * 0.003f).toInt())
            // 面板遮挡区的针孔点密度低，单独用更低的“变化针孔数”阈值感知面板下方的页面切换/台词更新
            val holeChangeThreshold = if (holeCount > 0) max(3, (holeCount * 0.03f).toInt()) else Int.MAX_VALUE
            if (changedCount >= changeThreshold || holeChanges >= holeChangeThreshold) {
                if (changeSeqStart == 0L) {
                    AppLog.i("auto change grid=$changedCount/$changeThreshold hole=$holeChanges/$holeChangeThreshold")
                }
                lastChangeAt = now
                if (changeSeqStart == 0L) changeSeqStart = now
                autoAnchorVals = vals
            }
            lastVals = vals
            val settleMs = settings.autoSettleMs.toLong()
            val settled = now - lastChangeAt >= settleMs
            val stuck = changeSeqStart != 0L && now - changeSeqStart > 4500L && now - lastChangeAt >= 200L
            if (!settled && !stuck) return false
            changeSeqStart = 0L
            val base = baselineVals
            if (base == null || base.size != vals.size) {
                // 首次运行：稳定后翻译当前画面
                return true
            }
            val diffBase = if (base.size == vals.size) {
                ProbePlanner.changedCount(vals, base)
            } else 0
            val diffHoles = if (holeCount > 0 && base.size == vals.size) {
                ProbePlanner.changedCountRange(vals, base, holeStart)
            } else 0
            val triggerThreshold = max(8, (n * 0.0035f).toInt())
            val holeTriggerThreshold = if (holeCount > 0) max(3, (holeCount * 0.025f).toInt()) else Int.MAX_VALUE
            val trigger = diffBase >= triggerThreshold || diffHoles >= holeTriggerThreshold
            if (trigger) {
                AppLog.i("auto trigger grid=$diffBase/$triggerThreshold hole=$diffHoles/$holeTriggerThreshold")
            }
            if (!trigger) {
                lastChangeAt = now
                baselineVals = vals
                autoAnchorVals = vals
            }
            return trigger
        }
    }

    // ---------------- 抓帧 + OCR + 翻译 ----------------

    @Synchronized
    private fun triggerTranslation(auto: Boolean) {
        if (overlay == null) return
        if (processing && auto) return
        generation++
        val gen = generation
        pipelineJob?.cancel()
        processing = true
        updateBall(FloatingBallView.State.BUSY)
        pipelineJob = mainScope.launch(bgDispatcher) {
            runPipeline(auto, gen)
        }
    }

    private suspend fun runPipeline(auto: Boolean, gen: Long) {
        var frame: Bitmap? = null
        val tPipeline = SystemClock.uptimeMillis()
        try {
            val ov = overlay ?: return
            val cap = capturer ?: return
            val model = ModelStore.translationModel(this)
            if (model == null || !ModelStore.isReady(this)) {
                fail(gen, "模型未就绪，请先在 App 中导入离线模型包")
                return
            }
            // 1. 隐藏自家悬浮窗后抓干净帧（先记录隐藏时间，优先取隐藏之后合成的新帧）
            withContext(Dispatchers.Main) {
                cap.markOverlaysHidden()
                ov.hideForCapture()
            }
            frame = cap.grabCleanFrame()
            // 若抓到的帧仍含自家译文面板（隐藏尚未合成进画面，常见于静止画面/系统繁忙），重试抓帧
            if (frame != null && ov.frameShowsTranslation(frame)) {
                AppLog.w("captured frame still shows overlay, retrying clean grab")
                try {
                    frame?.recycle()
                } catch (_: Throwable) {
                }
                frame = cap.grabCleanFrame(settleMs = 120, timeoutMs = 500)
                if (frame != null && ov.frameShowsTranslation(frame)) {
                    val cached = cap.cachedCleanCopy()
                    if (cached != null) {
                        AppLog.w("using cached clean frame fallback")
                        try {
                            frame?.recycle()
                        } catch (_: Throwable) {
                        }
                        frame = cached
                    }
                }
            }
            withContext(Dispatchers.Main) { ov.restoreBall() }
            if (gen != generation) return
            if (frame == null) {
                fail(gen, "未获取到屏幕画面")
                return
            }
            // 2. OCR 引擎
            val ocrErr = ensureOcrReady()
            if (ocrErr != null) {
                fail(gen, "OCR 模型不可用：$ocrErr")
                return
            }
            val frameFp = frameFingerprint(frame)
            if (auto) {
                val memo = synchronized(autoStateLock) { autoNoTextHash }
                if (memo != 0L && memo == frameFp) {
                    AppLog.i("auto skip OCR: same no-text frame")
                    withContext(Dispatchers.Main) {
                        if (gen == generation) ov.clearTranslation()
                    }
                    updateBall(FloatingBallView.State.IDLE)
                    markBaselineAfterPipeline()
                    return
                }
            }
            // 3. OCR + 分组
            val roiI = computeRoi(frame.width, frame.height)
            val roi = Rect(roiI.left, roiI.top, roiI.right, roiI.bottom)
            val mode = settings.workMode
            val quality = settings.ocrQuality
            val result = ScreenPipeline.recognize(frame, roi, ScreenPipeline.Config(mode, quality.maxSide, quality.maxPixels))
            if (gen != generation) return
            AppLog.i("OCR ${result.units.size} units, ${result.allLines.size} lines, ${result.elapsedMs}ms src=${result.detectedSource}")
            if (result.units.isNotEmpty()) {
                AppLog.i("units: " + result.units.joinToString(" | ") { it.text }.take(400))
            }

            if (result.units.isEmpty()) {
                lastBlocks = emptyList()
                lastOcrText = ""
                if (auto) {
                    synchronized(autoStateLock) { autoNoTextHash = frameFp }
                }
                withContext(Dispatchers.Main) {
                    if (gen != generation) return@withContext
                    ov.clearTranslation()
                    if (!auto) toast("未识别到文字")
                }
                updateBall(FloatingBallView.State.EMPTY)
                markBaselineAfterPipeline()
                return
            }
            if (auto) {
                synchronized(autoStateLock) { autoNoTextHash = 0L }
            }
            val pageText = result.units.joinToString("\n") {
                "${it.text}|${it.box.left.toInt()},${it.box.top.toInt()},${it.box.right.toInt()},${it.box.bottom.toInt()}"
            }
            if (auto && pageText == lastOcrText && ov.hasTranslation()) {
                synchronized(autoStateLock) {
                    autoPendingText = ""
                    autoPendingSince = 0L
                    autoForceReadAt = 0L
                }
                withContext(Dispatchers.Main) {
                    if (gen != generation) return@withContext
                    ov.revealTranslation()
                }
                updateBall(FloatingBallView.State.IDLE)
                markBaselineAfterPipeline()
                return
            }

            // 4. 原文已是目标语言：不翻译，也不覆盖原文
            val sourceSetting = settings.sourceLang
            val tgtCode = settings.targetLang
            val srcCode = if (sourceSetting == Languages.AUTO) result.detectedSource else sourceSetting
            if (sourceSetting == Languages.AUTO && result.detectedSource.isNotEmpty() &&
                !Languages.isSameLanguage(result.detectedSource, tgtCode) &&
                settings.lastSourceLang != result.detectedSource
            ) {
                settings.lastSourceLang = result.detectedSource
            }
            if (Languages.isSameLanguage(srcCode, tgtCode)) {
                AppLog.i("pipeline skip same-language src=$srcCode tgt=$tgtCode units=${result.units.size}")
                lastBlocks = emptyList()
                lastOcrText = pageText
                synchronized(autoStateLock) {
                    autoPendingText = ""
                    autoPendingSince = 0L
                    autoForceReadAt = 0L
                }
                withContext(Dispatchers.Main) {
                    if (gen != generation) return@withContext
                    ov.clearTranslation()
                    notifyStatus("原文已是目标语言")
                    if (!auto) toast("原文已是目标语言，无需翻译")
                }
                updateBall(FloatingBallView.State.IDLE)
                markBaselineAfterPipeline()
                return
            }

            // 自动模式打字机门控：句末标点/连续两次一致/2 秒上限才放行，避免翻译半截台词
            val showOriginal = settings.showOriginal
            val fontSizeSp = settings.fontSizeMode.sp
            val minTextSp = settings.minTextSp
            val displayStyle = settings.displayStyle
            val pinholes = settings.triggerMode == TriggerMode.AUTO
            if (auto) {
                val plainPageText = result.units.joinToString("\n") { it.text }
                if (shouldHoldTypewriter(plainPageText)) {
                    AppLog.i("typewriter gate hold: '${plainPageText.take(40)}'")
                    lastBlocks = emptyList()
                    lastOcrText = ""
                    withContext(Dispatchers.Main) {
                        if (gen != generation) return@withContext
                        ov.clearTranslation()
                    }
                    updateBall(FloatingBallView.State.IDLE)
                    markBaselineAfterPipeline()
                    return
                }
            }

            // 交付层去重：同画面/同译文/同显示配置（帧指纹也一致）时不重复渲染
            val renderSig = renderSignature(
                result, mode, displayStyle, showOriginal, fontSizeSp, minTextSp, pinholes,
                frameFp, srcCode, tgtCode
            )
            if (auto && renderSig == lastRenderSig && ov.hasTranslation()) {
                AppLog.i("delivery dedup: identical render signature, reuse existing overlay")
                withContext(Dispatchers.Main) {
                    if (gen != generation) return@withContext
                    ov.revealTranslation()
                }
                updateBall(FloatingBallView.State.IDLE)
                markBaselineAfterPipeline()
                return
            }

            // 5. 翻译（逐单元，渐进渲染；译文经质量校验，异常译文不覆盖原文）
            VoxEngine.configure(applicationContext, model)
            AppLog.i("translate ${result.units.size} units $srcCode->$tgtCode")
            val translated = ArrayList<DisplayBlock>(result.units.size)
            var lastRenderAt = 0L
            var lastRenderedAtIdx = -1
            var invalidCount = 0
            val totalUnits = result.units.size
            // 原位覆盖：先给全部待译块放骨架占位，译文逐块返回后原位替换；校验跳过的块移除占位
            val pendingBlocks = result.units.map { pendingBlock(it) }
            val overlayItems = arrayOfNulls<RenderItem>(totalUnits)
            for (i in 0 until totalUnits) overlayItems[i] = RenderItem.Pending(pendingBlocks[i])
            val reuseMap = HashMap<String, PreparedOverlay.Panel>()
            if (displayStyle == DisplayStyle.OVERLAY && totalUnits > 0) {
                renderItemsAsync(
                    overlayItems.filterNotNull(), mode, showOriginal, fontSizeSp, minTextSp,
                    frame, pinholes, genCheck = gen, reuse = reuseMap
                )
            }
            for ((idx, unit) in result.units.withIndex()) {
                if (gen != generation) return
                val rawTranslation = VoxEngine.translateText(unit.text, srcCode, tgtCode)
                if (gen != generation) return
                val check = TranslationValidator.validate(unit.text, rawTranslation, srcCode, tgtCode)
                if (!check.ok) {
                    invalidCount++
                    AppLog.w("translate invalid reason=${check.reason} src='${unit.text.take(60)}' tr='${rawTranslation.take(60)}'")
                    overlayItems[idx] = null
                    continue
                }
                val disp = DisplayBlock(
                    rect = RectF(unit.box),
                    eraseRects = unit.eraseRects,
                    text = check.text,
                    original = unit.text,
                    bubble = unit.bubble,
                    vertical = unit.vertical,
                    lineRects = unit.lines.map { RectF(it.left, it.top, it.right, it.bottom) }
                )
                translated.add(disp)
                overlayItems[idx] = RenderItem.Translated(disp)
                // 渐进渲染节流：首/尾单元必渲染，中间每 ~140ms 渲染一次，避免多气泡页重复重排
                val now = SystemClock.uptimeMillis()
                if (translated.size == 1 || idx == totalUnits - 1 || now - lastRenderAt >= 140L) {
                    lastRenderAt = now
                    lastRenderedAtIdx = idx
                    if (displayStyle == DisplayStyle.CARD) {
                        showCardAsync(translated.toList(), mode, showOriginal, fontSizeSp, pinholes, gen)
                    } else {
                        renderItemsAsync(
                            overlayItems.filterNotNull(), mode, showOriginal, fontSizeSp, minTextSp,
                            frame, pinholes, genCheck = gen, reuse = reuseMap
                        )
                    }
                }
            }
            if (translated.isNotEmpty() && lastRenderedAtIdx != totalUnits - 1) {
                // 末尾单元被校验跳过时，确保移除其占位/把已加入的最后一个译文块渲染出来
                if (displayStyle == DisplayStyle.CARD) {
                    showCardAsync(translated.toList(), mode, showOriginal, fontSizeSp, pinholes, gen)
                } else {
                    renderItemsAsync(
                        overlayItems.filterNotNull(), mode, showOriginal, fontSizeSp, minTextSp,
                        frame, pinholes, genCheck = gen, reuse = reuseMap
                    )
                }
            }
            if (invalidCount > 0) AppLog.i("translate invalid=$invalidCount/$totalUnits")
            if (translated.isEmpty()) {
                lastBlocks = emptyList()
                lastOcrText = ""
                withContext(Dispatchers.Main) {
                    if (gen != generation) return@withContext
                    overlay?.clearTranslation()
                    toast("未得到有效译文，已保留原文")
                }
                updateBall(FloatingBallView.State.ERROR)
                markBaselineAfterPipeline()
                return
            }
            lastBlocks = translated.toList()
            lastOcrText = pageText
            lastRenderSig = renderSig
            AppLog.i("pipeline done units=${translated.size} invalid=$invalidCount ocr=${result.elapsedMs}ms total=${SystemClock.uptimeMillis() - tPipeline}ms")
            withContext(Dispatchers.Main) {
                if (gen != generation) return@withContext
                notifyStatus("已翻译 ${translated.size} 处")
            }
            updateBall(FloatingBallView.State.DONE)
            markBaselineAfterPipeline()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (e is OutOfMemoryError) {
                try {
                    capturer?.trimCache()
                } catch (_: Throwable) {
                }
                VoxEngine.trimMemory()
                AppLog.w("OutOfMemoryError during pipeline, caches trimmed")
            }
            AppLog.e("pipeline failed", e)
            fail(gen, e.message ?: e.toString())
        } finally {
            if (gen == generation) {
                processing = false
                overlay?.restoreBall()
            }
            try {
                frame?.recycle()
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * 用触发时的探针采样值作为新基线：慢速 OCR 完成时画面可能已切到新页面，
     * 若直接用“流程结束时的画面”当基线，会把未处理的新页面误判为已处理而不再触发。
     */
    private fun markBaselineAfterPipeline() {
        synchronized(autoStateLock) {
            val tv = autoTriggerVals
            autoTriggerVals = null
            if (tv != null && cachedProbes.isNotEmpty() && tv.size == cachedProbes.size) {
                baselineVals = tv
                autoAnchorVals = tv
                lastVals = null
                pendingBaseline = true
                needBaseline = false
            } else {
                pendingBaseline = true
                needBaseline = true
            }
        }
    }

    /** 帧指纹：16×16 稀疏采样 FNV-1a，用于无文字帧记忆与交付层去重。 */
    private fun frameFingerprint(frame: Bitmap): Long {
        var h = -3750763034362895579L
        fun mix(v: Long) {
            h = (h xor v) * 1099511628211L
        }
        mix(frame.width.toLong())
        mix(frame.height.toLong())
        val stepX = max(1, frame.width / 16)
        val stepY = max(1, frame.height / 16)
        var y = stepY / 2
        while (y < frame.height) {
            var x = stepX / 2
            while (x < frame.width) {
                val c = frame.getPixel(x, y)
                mix((c and 0x00FFFFFF).toLong())
                x += stepX
            }
            y += stepY
        }
        return h
    }

    private fun renderSignature(
        result: PipelineResult,
        mode: WorkMode,
        style: DisplayStyle,
        showOriginal: Boolean,
        fontSizeSp: Int,
        minTextSp: Int,
        pinholes: Boolean,
        frameFp: Long,
        srcCode: String,
        tgtCode: String
    ): Long {
        var h = -3750763034362895579L
        fun mix(v: Long) {
            h = (h xor v) * 1099511628211L
        }
        mix(mode.ordinal.toLong())
        mix(style.ordinal.toLong())
        mix(if (showOriginal) 1L else 0L)
        mix(fontSizeSp.toLong())
        mix(minTextSp.toLong())
        mix(if (pinholes) 1L else 0L)
        mix(frameFp)
        mix(srcCode.hashCode().toLong())
        mix(tgtCode.hashCode().toLong())
        for (u in result.units) {
            mix(u.text.hashCode().toLong())
            mix(u.box.left.toInt().toLong())
            mix(u.box.top.toInt().toLong())
            mix(u.box.right.toInt().toLong())
            mix(u.box.bottom.toInt().toLong())
            mix(if (u.vertical) 1L else 0L)
            mix(if (u.bubble) 1L else 0L)
            for (r in u.eraseRects) {
                mix(r.left.toInt().toLong())
                mix(r.top.toInt().toLong())
                mix(r.right.toInt().toLong())
                mix(r.bottom.toInt().toLong())
            }
        }
        return h
    }

    /** 句末边界：忽略尾随引号/括号后，以句末标点或音乐符结束。 */
    private fun typewriterEndsBoundary(text: String): Boolean {
        var t = text.trimEnd()
        while (t.isNotEmpty() && t.last() in "」』】）)〕〉》”’\"'") {
            t = t.dropLast(1).trimEnd()
        }
        val c = t.lastOrNull() ?: return false
        return c in "。！？.!?…‥♪"
    }

    /**
     * 打字机门控：放行条件 = 句末边界 / 与上一次 OCR 文本完全相同 / 自首次出现起等待 ≥2 秒。
     * 挂起时安排 300ms 后强制重读，不依赖画面探针变化。
     */
    private fun shouldHoldTypewriter(plainText: String): Boolean {
        val now = SystemClock.uptimeMillis()
        synchronized(autoStateLock) {
            val prev = autoPendingText
            if (prev.isNotEmpty() && plainText == prev) {
                autoPendingText = ""
                autoPendingSince = 0L
                autoForceReadAt = 0L
                return false
            }
            if (prev.isEmpty()) autoPendingSince = now
            autoPendingText = plainText
            if (typewriterEndsBoundary(plainText) || now - autoPendingSince >= 2000L) {
                autoPendingText = ""
                autoPendingSince = 0L
                autoForceReadAt = 0L
                return false
            }
            autoForceReadAt = now + 300L
            return true
        }
    }

    private suspend fun fail(gen: Long, msg: String) {
        if (gen != generation) return
        mainHandler.post {
            if (overlay?.hasSkeletonPanels() == true) {
                // 异常发生在翻译中途：直接清掉含占位的半成品层，避免骨架长期挂在屏上
                overlay?.clearTranslation()
            } else {
                overlay?.revealTranslation()
            }
            toast(msg)
        }
        updateBall(FloatingBallView.State.ERROR)
        markBaselineAfterPipeline()
    }

    /** 把未译单元包装成占位块（骨架显示只需要原文几何与原文文本）。 */
    private fun pendingBlock(unit: TextUnit): DisplayBlock = DisplayBlock(
        rect = RectF(unit.box),
        eraseRects = unit.eraseRects,
        text = "",
        original = unit.text,
        bubble = unit.bubble,
        vertical = unit.vertical,
        lineRects = unit.lines.map { RectF(it.left, it.top, it.right, it.bottom) }
    )

    private suspend fun showCardAsync(
        blocks: List<DisplayBlock>,
        mode: WorkMode,
        showOriginal: Boolean,
        fontSizeSp: Int,
        pinholes: Boolean,
        genCheck: Long?
    ) {
        withContext(Dispatchers.Main) {
            if (genCheck == null || genCheck == generation) {
                overlay?.showCard(blocks, mode, showOriginal, fontSizeSp, pinholes)
            }
        }
    }

    /**
     * 在后台线程完成译文/占位块采样、排版、亮度预补偿，再切回主线程应用；frame 由调用方保持存活。
     * [reuse] 为同一帧流水线内已渲染的 Panel（按 key 复用：占位块被译文块替换时才重绘）。
     */
    private suspend fun renderItemsAsync(
        items: List<RenderItem>,
        mode: WorkMode,
        showOriginal: Boolean,
        fontSizeSp: Int,
        minTextSp: Int,
        frame: Bitmap?,
        pinholes: Boolean,
        genCheck: Long? = null,
        reuse: MutableMap<String, PreparedOverlay.Panel>? = null
    ): PreparedOverlay? {
        if (overlay == null) return null
        var f = frame
        var owned = false
        if (f == null) {
            f = capturer?.cachedCleanCopy()
            owned = f != null
        }
        val prepared = try {
            TranslationRenderer.prepare(this, items, mode, showOriginal, fontSizeSp, minTextSp, f, pinholes, reuse)
        } catch (t: Throwable) {
            AppLog.e("render prepare failed", t)
            null
        } finally {
            if (owned) {
                try {
                    f?.recycle()
                } catch (_: Throwable) {
                }
            }
        }
        if (prepared == null) {
            withContext(Dispatchers.Main) {
                if (genCheck == null || genCheck == generation) toast("译文渲染失败")
            }
            return null
        }
        if (reuse != null) {
            for (p in prepared.blocks) reuse[p.key] = p
        }
        withContext(Dispatchers.Main) {
            if (genCheck == null || genCheck == generation) {
                overlay?.showInPlacePrepared(prepared)
            }
        }
        return prepared
    }

    // ---------------- ScreenCapturer.Listener ----------------

    override fun onProjectionStopped() {
        AppLog.i("projection stopped")
        mainHandler.post {
            toast("屏幕采集已停止")
            stopSelfSafely()
        }
    }

    override fun onCapturedSizeChanged(width: Int, height: Int) {
        AppLog.i("captured size changed ${width}x$height")
        mainHandler.post {
            overlay?.onScreenSizeChanged(width, height)
            lastOcrText = ""
            lastBlocks = emptyList()
            resetAutoState()
        }
    }
}
