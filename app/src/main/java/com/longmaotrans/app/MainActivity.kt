package com.longmaotrans.app

import android.Manifest
import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.method.ScrollingMovementMethod
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.longmaotrans.app.core.AppLog
import com.longmaotrans.app.core.Diagnostics
import com.longmaotrans.app.core.DisplayStyle
import com.longmaotrans.app.core.FontSizeMode
import com.longmaotrans.app.core.ModelPackImporter
import com.longmaotrans.app.core.ModelStore
import com.longmaotrans.app.core.OcrQuality
import com.longmaotrans.app.core.SettingsStore
import com.longmaotrans.app.core.TriggerMode
import com.longmaotrans.app.core.WorkMode
import com.longmaotrans.app.databinding.ActivityMainBinding
import com.longmaotrans.app.engine.CpuTopology
import com.longmaotrans.app.engine.Languages
import com.longmaotrans.app.service.CaptureConsentActivity
import com.longmaotrans.app.service.FloatingService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private lateinit var settings: SettingsStore

    private var refreshing = false
    private var importingPack = false
    private var importCancelFlag: AtomicBoolean? = null
    private var pendingStartAfterOverlay = false
    private var justLaunchedConsent = false
    private var checkingAbnormal = false

    private val importPackLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) startImportPack(uri)
    }

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            refreshUi()
            if (!granted) {
                // 被拒绝后引导到系统通知设置，避免用户找不到开关
                openNotificationSettings()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        settings = SettingsStore(this)

        setupListeners()
        requestNotificationPermissionIfNeeded()
        refreshUi()
    }

    override fun onResume() {
        super.onResume()
        refreshUi()
        checkAbnormalTermination()
        if (pendingStartAfterOverlay && Settings.canDrawOverlays(this)) {
            pendingStartAfterOverlay = false
            startConsentFlow()
            return
        }
        if (justLaunchedConsent) {
            binding.root.postDelayed({
                if (justLaunchedConsent) {
                    justLaunchedConsent = false
                    if (FloatingService.isRunning) {
                        toast("悬浮球已开启")
                        refreshUi()
                        binding.root.postDelayed({ moveTaskToBack(true) }, 600)
                    }
                }
            }, 700)
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun setupListeners() {
        binding.btnStart.setOnClickListener { onStartClicked() }
        binding.btnImportPack.setOnClickListener {
            if (importingPack) {
                importCancelFlag?.set(true)
                binding.btnImportPack.isEnabled = false
                binding.btnImportPack.text = "正在取消…"
                return@setOnClickListener
            }
            try {
                importPackLauncher.launch(arrayOf("application/zip", "application/octet-stream", "application/x-zip-compressed", "*/*"))
            } catch (t: Throwable) {
                toast("无法打开文件选择器：${t.message}")
            }
        }
        binding.cardModeGame.setOnClickListener {
            if (settings.workMode != WorkMode.GAME) {
                settings.workMode = WorkMode.GAME
                refreshUi()
                toast("已切换：游戏模式")
            }
        }
        binding.cardModeManga.setOnClickListener {
            if (settings.workMode != WorkMode.MANGA) {
                settings.workMode = WorkMode.MANGA
                refreshUi()
                toast("已切换：漫画阅读")
            }
        }
        binding.toggleTrigger.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (refreshing || !isChecked) return@addOnButtonCheckedListener
            settings.triggerMode = if (checkedId == R.id.btnAuto) TriggerMode.AUTO else TriggerMode.MANUAL
            refreshUi()
        }
        binding.toggleDisplay.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (refreshing || !isChecked) return@addOnButtonCheckedListener
            settings.displayStyle = if (checkedId == R.id.btnCard) DisplayStyle.CARD else DisplayStyle.OVERLAY
            refreshUi()
        }
        binding.toggleQuality.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (refreshing || !isChecked) return@addOnButtonCheckedListener
            settings.ocrQuality = when (checkedId) {
                R.id.btnQFast -> OcrQuality.FAST
                R.id.btnQSharp -> OcrQuality.SHARP
                else -> OcrQuality.BALANCED
            }
            refreshUi()
        }
        binding.toggleFont.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (refreshing || !isChecked) return@addOnButtonCheckedListener
            settings.fontSizeMode = when (checkedId) {
                R.id.btnFontSmall -> FontSizeMode.SMALL
                R.id.btnFontMedium -> FontSizeMode.MEDIUM
                R.id.btnFontLarge -> FontSizeMode.LARGE
                else -> FontSizeMode.AUTO
            }
            refreshUi()
        }
        binding.switchOriginal.setOnCheckedChangeListener { _, isChecked ->
            if (!refreshing) settings.showOriginal = isChecked
        }
        binding.rowSource.setOnClickListener { showLanguageDialog(source = true) }
        binding.rowTarget.setOnClickListener { showLanguageDialog(source = false) }
        binding.rowRegion.setOnClickListener { onRegionRowClicked() }
        binding.rowAutoSettle.setOnClickListener { showAutoSettleDialog() }
        binding.rowMinText.setOnClickListener { showMinTextDialog() }
        binding.rowHardware.setOnClickListener { showHardwareDialog() }
        binding.rowDiagnostics.setOnClickListener { exportDiagnostics() }
        binding.btnLicenses.setOnClickListener { showLicensesDialog() }
        binding.rowHealthOverlay.setOnClickListener { openOverlaySettings() }
        binding.rowHealthNotif.setOnClickListener { onHealthNotifClicked() }
        binding.rowHealthBattery.setOnClickListener { showPowerDialog() }
    }

    private fun onStartClicked() {
        if (FloatingService.isRunning) {
            stopService(Intent(this, FloatingService::class.java))
            toast("已关闭悬浮翻译")
            binding.root.postDelayed({ refreshUi() }, 400)
            return
        }
        if (!ModelStore.isReady(this)) {
            toast("请先导入离线模型包")
            binding.scroll.post { binding.scroll.smoothScrollTo(0, binding.cardModel.top) }
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            pendingStartAfterOverlay = true
            try {
                startActivity(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
                )
                toast("请允许「显示在其他应用上层」，返回后将继续开启")
            } catch (t: Throwable) {
                pendingStartAfterOverlay = false
                toast("无法打开悬浮窗权限设置：${t.message}")
            }
            return
        }
        if (!isPowerPolicyOk() && !settings.powerGuideAck) {
            showPowerStartDialog()
            return
        }
        startConsentFlow()
    }

    // ---------------- 异常退出检测与本地诊断导出 ----------------

    private fun checkAbnormalTermination() {
        if (checkingAbnormal || FloatingService.isRunning) return
        checkingAbnormal = true
        try {
            val crash = Diagnostics.readCrashMarker(this)
            if (crash != null) {
                Diagnostics.clearCrashMarker(this)
                Diagnostics.clearRunMarker(this)
                val brief = crash.lineSequence().take(4).joinToString("\n")
                MaterialAlertDialogBuilder(this)
                    .setTitle("检测到上次异常退出")
                    .setMessage("龙猫翻译上次没有正常结束。\n\n$brief\n\n建议在「运行保障」中将电池策略设为无限制；如反复出现，可导出诊断信息反馈。")
                    .setPositiveButton("导出诊断") { _, _ -> exportDiagnostics() }
                    .setNegativeButton("关闭", null)
                    .show()
                return
            }
            if (Diagnostics.hasAbnormalRunMarker(this, false)) {
                Diagnostics.clearRunMarker(this)
                MaterialAlertDialogBuilder(this)
                    .setTitle("悬浮翻译曾异常中断")
                    .setMessage("上次悬浮翻译未正常结束（进程可能被系统清理）。\n\n若频繁出现，请将电池策略设为「无限制」，并在应用详情中允许自启动 / 后台运行。")
                    .setPositiveButton("查看电池策略") { _, _ -> showPowerDialog() }
                    .setNegativeButton("关闭", null)
                    .show()
            }
        } catch (_: Throwable) {
        } finally {
            checkingAbnormal = false
        }
    }

    private fun exportDiagnostics() {
        try {
            val file = Diagnostics.exportReport(this, FloatingService.isRunning)
            if (file == null) {
                toast("无法导出诊断文件")
                return
            }
            AppLog.i("diagnostics exported: ${file.absolutePath}")
            MaterialAlertDialogBuilder(this)
                .setTitle("诊断信息已导出")
                .setMessage("已生成本地诊断文件（不含屏幕截图；日志可能含少量识别/翻译文本片段）：\n${file.absolutePath}\n\n可复制诊断内容发送给开发者排查问题。")
                .setPositiveButton("复制诊断内容") { _, _ ->
                    try {
                        val cm = getSystemService(ClipboardManager::class.java)
                        cm?.setPrimaryClip(ClipData.newPlainText("LongMaoTrans diagnostics", file.readText()))
                        toast("诊断内容已复制到剪贴板")
                    } catch (t: Throwable) {
                        toast("复制失败：${t.message}")
                    }
                }
                .setNegativeButton("关闭", null)
                .show()
        } catch (t: Throwable) {
            AppLog.e("export diagnostics failed", t)
            toast("导出失败：${t.message}")
        }
    }

    // ---------------- 运行保障（权限 / 电池策略） ----------------

    private fun isIgnoringBatteryOptimizations(): Boolean = try {
        val pm = getSystemService(PowerManager::class.java)
        pm == null || pm.isIgnoringBatteryOptimizations(packageName)
    } catch (_: Throwable) {
        true
    }

    private fun isBackgroundRestricted(): Boolean = try {
        getSystemService(ActivityManager::class.java).isBackgroundRestricted
    } catch (_: Throwable) {
        false
    }

    private fun isPowerSaveMode(): Boolean = try {
        getSystemService(PowerManager::class.java)?.isPowerSaveMode == true
    } catch (_: Throwable) {
        false
    }

    private fun isPowerPolicyOk(): Boolean = isIgnoringBatteryOptimizations() && !isBackgroundRestricted()

    private fun hasNotificationPermission(): Boolean {
        return Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    }

    private fun refreshHealthUi(ready: Boolean) {
        val overlayOk = Settings.canDrawOverlays(this)
        val notifOk = hasNotificationPermission()
        val ignoring = isIgnoringBatteryOptimizations()
        val bgRestricted = isBackgroundRestricted()
        val powerSave = isPowerSaveMode()
        val powerOk = ignoring && !bgRestricted
        if (powerOk) settings.powerGuideAck = false

        val okColor = 0xFF2E9E6B.toInt()
        val warnColor = 0xFFD97706.toInt()

        binding.tvHealthOverlay.text = if (overlayOk) "已授权" else "去开启"
        binding.tvHealthOverlay.setTextColor(if (overlayOk) okColor else warnColor)
        binding.tvHealthNotif.text = if (notifOk) "已允许" else "去开启"
        binding.tvHealthNotif.setTextColor(if (notifOk) okColor else warnColor)

        binding.tvHealthBattery.text = if (powerOk) {
            if (powerSave) "无限制 · 省电中" else "无限制"
        } else {
            "受限 · 去设置"
        }
        binding.tvHealthBattery.setTextColor(if (powerOk) okColor else warnColor)

        val issues = listOf(!ready, !overlayOk, !notifOk, !powerOk).count { it }
        binding.tvHealthSummary.text = if (issues == 0) "全部正常" else "$issues 项待处理"
        binding.tvHealthSummary.setTextColor(if (issues == 0) okColor else warnColor)
    }

    private fun openOverlaySettings() {
        try {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        } catch (t: Throwable) {
            toast("无法打开悬浮窗权限设置：${t.message}")
        }
    }

    private fun openNotificationSettings() {
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                startActivity(
                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                )
            } else {
                openAppDetails()
            }
        } catch (_: Throwable) {
            openAppDetails()
        }
    }

    private fun onHealthNotifClicked() {
        if (!hasNotificationPermission() && Build.VERSION.SDK_INT >= 33) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else if (!hasNotificationPermission()) {
            openNotificationSettings()
        } else {
            openNotificationSettings()
        }
    }

    private fun openAppDetails() {
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        } catch (t: Throwable) {
            toast("无法打开应用详情：${t.message}")
        }
    }

    private fun requestIgnoreBatteryOptimization() {
        try {
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
            )
            toast("请在弹窗中选择「允许」，将电池策略设为无限制")
        } catch (_: Throwable) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                toast("请找到「龙猫翻译」并设为无限制")
            } catch (_: Throwable) {
                openAppDetails()
                toast("请在本应用的电池 / 省电策略中设为无限制")
            }
        }
    }

    private fun showPowerDialog() {
        val ignoring = isIgnoringBatteryOptimizations()
        val bgRestricted = isBackgroundRestricted()
        val powerSave = isPowerSaveMode()
        val status = buildString {
            append("当前：")
            append(if (ignoring) "电池优化无限制" else "电池优化受限")
            if (bgRestricted) append(" · 后台受限")
            if (powerSave) append(" · 省电模式")
            append("\n\n建议设为「无限制」，避免游戏或锁屏时被系统清理。部分机型还需在应用详情中允许自启动 / 后台运行。")
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("电池策略")
            .setMessage(status)
            .setPositiveButton("设为无限制") { _, _ -> requestIgnoreBatteryOptimization() }
            .setNeutralButton("应用详情") { _, _ ->
                openAppDetails()
                toast("请设为无限制并允许自启动")
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun showPowerStartDialog() {
        MaterialAlertDialogBuilder(this)
            .setTitle("建议关闭电池限制")
            .setMessage("当前电池策略受限，后台运行可能被系统中断。\n\n建议设为「无限制」；也可先直接开始，稍后在「运行保障」中调整。")
            .setPositiveButton("去设置") { _, _ -> requestIgnoreBatteryOptimization() }
            .setNeutralButton("直接开始") { _, _ ->
                settings.powerGuideAck = true
                startConsentFlow()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun startConsentFlow() {
        justLaunchedConsent = true
        try {
            startActivity(Intent(this, CaptureConsentActivity::class.java))
        } catch (t: Throwable) {
            justLaunchedConsent = false
            AppLog.e("start CaptureConsentActivity failed", t)
            toast("无法发起录屏授权：${t.message}")
        }
    }

    private fun onRegionRowClicked() {
        if (settings.regionNorm == null) {
            toast(if (FloatingService.isRunning) "长按悬浮球 → 框选区域" else "开启悬浮翻译后可框选区域")
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("识别区域")
            .setMessage("当前为自定义区域。运行时长按悬浮球可重新框选。")
            .setPositiveButton("恢复全屏") { _, _ ->
                settings.regionNorm = null
                refreshUi()
                toast("已恢复全屏识别")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showHardwareDialog() {
        val freqs = CpuTopology.readCpuMaxFreqs()
        val sum = CpuTopology.summarize(freqs)
        val totalMem = try {
            val am = getSystemService(ActivityManager::class.java)
            val mi = ActivityManager.MemoryInfo()
            am.getMemoryInfo(mi)
            mi.totalMem
        } catch (_: Throwable) {
            0L
        }
        val workers = CpuTopology.maxWorkers(totalMem)
        val ocrThreads = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4)
        val soc = if (Build.VERSION.SDK_INT >= 31) {
            listOf(Build.SOC_MANUFACTURER ?: "", Build.SOC_MODEL ?: "").filter { it.isNotBlank() }.joinToString(" ")
        } else {
            Build.HARDWARE ?: ""
        }
        val memText = if (totalMem > 0) String.format(java.util.Locale.US, "%.0f GB", totalMem / 1_000_000_000.0) else "未知"
        val content = buildString {
            appendLine("设备：${Build.MANUFACTURER} ${Build.MODEL}（$soc）")
            appendLine()
            appendLine("CPU")
            if (sum.totalCores > 0) {
                appendLine("· ${sum.totalCores} 核，大核 ${sum.bigCores} → 翻译线程 ${sum.threads}")
            } else {
                appendLine("· 未读到频率信息，翻译线程回退 4")
            }
            appendLine("· OCR 线程 $ocrThreads")
            appendLine("· 内存 $memText → 翻译 worker 上限 $workers")
            appendLine()
            appendLine("翻译后端")
            appendLine("· KleidiAI CPU，随包 7 个 armv8 / armv9 变体自动选择")
            appendLine("· GPU 实测不可用或更慢；Hexagon NPU 不适配当前架构")
            appendLine()
            appendLine("调度")
            appendLine("· 采样、排版与亮度预补偿均在后台线程")
            appendLine("· 译文 LRU 缓存 256 条；空闲 2.5 分钟的 worker 自动回收")
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("运行环境")
            .setMessage(content.trim())
            .setPositiveButton("关闭", null)
            .show()
    }

    private fun showAutoSettleDialog() {        val options = listOf(
            350 to "灵敏（约 0.35 秒）",
            550 to "标准（约 0.55 秒）",
            850 to "稳定（约 0.85 秒）"
        )
        val labels = options.map { it.second }.toTypedArray()
        val current = settings.autoSettleMs
        val checked = options.indices.minByOrNull { kotlin.math.abs(options[it].first - current) } ?: 1
        MaterialAlertDialogBuilder(this)
            .setTitle("停稳时间")
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                settings.autoSettleMs = options[which].first
                dialog.dismiss()
                refreshUi()
                toast("停稳：${options[which].second}")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showMinTextDialog() {
        val options = listOf(
            8 to "标准（8 sp）",
            10 to "偏大（10 sp）",
            12 to "大（12 sp）",
            14 to "特大（14 sp）"
        )
        val labels = options.map { it.second }.toTypedArray()
        val current = settings.minTextSp
        val checked = options.indices.minByOrNull { kotlin.math.abs(options[it].first - current) } ?: 0
        MaterialAlertDialogBuilder(this)
            .setTitle("最小字号")
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                settings.minTextSp = options[which].first
                dialog.dismiss()
                refreshUi()
                toast("最小字号：${options[which].second}")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showLanguageDialog(source: Boolean) {
        val codes: List<String> = if (source) {
            listOf(Languages.AUTO) + Languages.OCR_SOURCE_CODES
        } else {
            Languages.ALL.map { it.code }
        }
        val labels = codes.map { Languages.label(it) }.toTypedArray()
        val current = if (source) settings.sourceLang else settings.targetLang
        val checked = codes.indexOf(current).coerceAtLeast(0)
        MaterialAlertDialogBuilder(this)
            .setTitle(if (source) "源语言" else "目标语言")
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                val code = codes[which]
                if (source) {
                    if (code != Languages.AUTO && code == settings.targetLang) {
                        toast("源语言不能与目标语言相同")
                        return@setSingleChoiceItems
                    }
                    settings.sourceLang = code
                } else {
                    if (settings.sourceLang != Languages.AUTO && settings.sourceLang == code) {
                        toast("目标语言不能与源语言相同")
                        return@setSingleChoiceItems
                    }
                    settings.targetLang = code
                }
                dialog.dismiss()
                refreshUi()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun startImportPack(uri: Uri) {
        if (importingPack) return
        importingPack = true
        val cancelFlag = AtomicBoolean(false)
        importCancelFlag = cancelFlag
        binding.progressImport.visibility = View.VISIBLE
        binding.progressImport.progress = 0
        binding.tvImportText.visibility = View.VISIBLE
        binding.tvImportText.text = "正在读取模型包…"
        binding.btnImportPack.isEnabled = true
        binding.btnImportPack.text = "取消导入"
        lifecycleScope.launch {
            try {
                val name = withContext(Dispatchers.IO) {
                    ModelPackImporter.import(applicationContext, uri, cancelFlag) { p ->
                        val pct = if (p.total > 0) (p.copied * 100 / p.total).toInt().coerceIn(0, 100) else 0
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed && !cancelFlag.get()) {
                                binding.progressImport.progress = pct
                                binding.tvImportText.text =
                                    "${p.message}  $pct%  (${ModelStore.formatSize(p.copied)} / ${ModelStore.formatSize(p.total)})"
                            }
                        }
                    }
                }
                binding.tvImportText.text = "导入完成：$name"
                if (FloatingService.isRunning) {
                    stopService(Intent(this@MainActivity, FloatingService::class.java))
                    toast("离线模型导入完成，悬浮翻译已停止，请重新开启")
                } else {
                    toast("离线模型导入完成，可以开始使用了")
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                cancelFlag.set(true)
                throw e
            } catch (e: ModelPackImporter.ImportCancelledException) {
                binding.tvImportText.text = "已取消导入"
                toast("已取消导入")
            } catch (e: Throwable) {
                AppLog.e("import pack failed", e)
                val msg = e.message ?: e.toString()
                binding.tvImportText.text = "导入失败：$msg"
                MaterialAlertDialogBuilder(this@MainActivity)
                    .setTitle("导入失败")
                    .setMessage(msg)
                    .setPositiveButton("知道了", null)
                    .show()
            } finally {
                importingPack = false
                importCancelFlag = null
                binding.progressImport.visibility = View.GONE
                binding.btnImportPack.isEnabled = true
                refreshUi()
                binding.root.postDelayed({
                    if (!importingPack) {
                        binding.tvImportText.visibility = View.GONE
                    }
                }, 6000)
            }
        }
    }

    private fun refreshUi() {
        refreshing = true
        try {
            if (!Languages.isOcrSourceSupported(settings.sourceLang)) {
                settings.sourceLang = Languages.AUTO
            }
            val ready = ModelStore.isReady(this)
            if (ready) {
                binding.viewModelDot.setBackgroundResource(R.drawable.bg_dot_ok)
                binding.tvModelTitle.text = "离线模型已就绪"
                binding.tvModelSize.text = ModelStore.formatSize(ModelStore.totalModelBytes(this))
                binding.tvModelSub.text = "VoxNexus-MT-0.6B · PP-OCRv6 small"
            } else {
                binding.viewModelDot.setBackgroundResource(R.drawable.bg_dot_warning)
                binding.tvModelTitle.text = "未导入离线模型"
                binding.tvModelSize.text = ""
                binding.tvModelSub.text = "导入模型包（约 393 MB）"
            }
            if (!importingPack) {
                binding.btnImportPack.text = if (ready) "重新导入模型包" else "导入模型包"
            }

            val running = FloatingService.isRunning
            val powerOk = isPowerPolicyOk()
            if (running) {
                binding.tvHeroStatus.text = "运行中"
                binding.tvHeroStatus.setTextColor(0xFFFFFFFF.toInt())
                binding.tvHeroTitle.text = "悬浮翻译已开启"
                binding.tvHeroSub.text = if (!powerOk) "建议关闭电池限制" else "点按悬浮球翻译，长按打开菜单"
                binding.btnStart.text = "停止悬浮翻译"
                binding.btnStart.backgroundTintList = ColorStateList.valueOf(0xFFFFFFFF.toInt())
                binding.btnStart.setTextColor(0xFFD24040.toInt())
            } else {
                binding.tvHeroStatus.text = "未开启"
                binding.tvHeroStatus.setTextColor(0xE6FFFFFF.toInt())
                binding.tvHeroTitle.text = "开启悬浮翻译"
                binding.tvHeroSub.text = if (!powerOk) "建议先关闭电池限制" else "点按悬浮球即可翻译"
                binding.btnStart.text = "开始悬浮翻译"
                binding.btnStart.backgroundTintList = ColorStateList.valueOf(0xFFFFFFFF.toInt())
                binding.btnStart.setTextColor(0xFF1B1E36.toInt())
            }

            val game = settings.workMode == WorkMode.GAME
            val strokeIdle = 0xFFE8E7E1.toInt()
            val strokeActive = 0xFF4F53D8.toInt()
            binding.cardModeGame.strokeWidth = if (game) dp(1.5f) else dp(1f)
            binding.cardModeGame.strokeColor = if (game) strokeActive else strokeIdle
            binding.cardModeGame.setCardBackgroundColor(if (game) 0xFFF6F6FE.toInt() else 0xFFFFFFFF.toInt())
            binding.cardModeManga.strokeWidth = if (!game) dp(1.5f) else dp(1f)
            binding.cardModeManga.strokeColor = if (!game) strokeActive else strokeIdle
            binding.cardModeManga.setCardBackgroundColor(if (!game) 0xFFF6F6FE.toInt() else 0xFFFFFFFF.toInt())

            val manual = settings.triggerMode == TriggerMode.MANUAL
            binding.toggleTrigger.check(if (manual) R.id.btnManual else R.id.btnAuto)
            binding.tvTriggerHint.text = if (manual) "点悬浮球触发一次" else "画面停稳后自动翻译"

            binding.tvSource.text = Languages.label(settings.sourceLang)
            binding.tvTarget.text = Languages.label(settings.targetLang)

            binding.toggleDisplay.check(if (settings.displayStyle == DisplayStyle.OVERLAY) R.id.btnInplace else R.id.btnCard)
            binding.tvRegion.text = if (settings.regionNorm == null) "全屏" else "自定义"
            binding.tvAutoSettle.text = when {
                settings.autoSettleMs <= 450 -> "灵敏 · 0.35s"
                settings.autoSettleMs <= 700 -> "标准 · 0.55s"
                else -> "稳定 · 0.85s"
            }
            binding.tvMinText.text = "${settings.minTextSp} sp"

            binding.toggleQuality.check(
                when (settings.ocrQuality) {
                    OcrQuality.FAST -> R.id.btnQFast
                    OcrQuality.BALANCED -> R.id.btnQBalanced
                    OcrQuality.SHARP -> R.id.btnQSharp
                }
            )
            binding.toggleFont.check(
                when (settings.fontSizeMode) {
                    FontSizeMode.AUTO -> R.id.btnFontAuto
                    FontSizeMode.SMALL -> R.id.btnFontSmall
                    FontSizeMode.MEDIUM -> R.id.btnFontMedium
                    FontSizeMode.LARGE -> R.id.btnFontLarge
                }
            )
            binding.switchOriginal.isChecked = settings.showOriginal

            val freqs = CpuTopology.readCpuMaxFreqs()
            val cpuSum = CpuTopology.summarize(freqs)
            binding.tvHardware.text = if (cpuSum.totalCores > 0) {
                "${cpuSum.totalCores} 核 · ${cpuSum.threads} 线程"
            } else {
                "CPU"
            }
            binding.tvTips.text = when {
                !ready -> "1  导入离线模型包\n2  开启悬浮翻译并授权\n3  点悬浮球翻译"
                !running -> "1  点「开始悬浮翻译」并授权录屏\n2  点悬浮球翻译，长按打开菜单\n3  通知栏可切换显示或停止"
                else -> "1  点悬浮球：翻译 / 暂停自动\n2  长按悬浮球：模式与区域\n3  通知栏：切换显示 / 停止"
            }
            refreshHealthUi(ready)

            val ver = try {
                packageManager.getPackageInfo(packageName, 0).versionName ?: "1.0.0"
            } catch (_: Throwable) {
                "1.0.0"
            }
            binding.tvFooter.text = "v$ver · 本地离线 · Powered by VoxNexus"
        } finally {
            refreshing = false
        }
    }

    private fun showLicensesDialog() {
        val content = buildString {
            appendLine("龙猫翻译 · 开源许可与模型声明")
            appendLine()
            appendLine("【翻译模型】VoxNexus-MT-0.6B-GGUF")
            appendLine("Powered by VoxNexus")
            appendLine("Copyright (c) 2026 CYBERNEXUS TECHNOLOGY PTE. LTD.")
            appendLine("Licensed under the VoxNexus MT Community License 1.0. Derived from T5Gemma 2, subject to the Gemma Terms of Use.")
            appendLine("商业使用时请阅读完整许可：VoxNexus MT Community License 1.0（年收入不超过 100 万美元的组织可免费商用，但需在首次使用前于 voxnexus.ai/community-license/register 注册；并在产品中展示 “Powered by VoxNexus”）。")
            appendLine()
            appendLine("VoxNexus 推理引擎：MIT License（Copyright (c) 2023-2026 The ggml authors, 2026 VoxNexus）")
            appendLine()
            appendLine("【文字识别】PP-OCRv6 small + RapidOCRLite")
            appendLine("RapidOCRLite v5.0.0a18 — Apache License 2.0 (RapidAI contributors)")
            appendLine("PP-OCRv6 small det/rec 与 PP-OCRv4 方向分类模型 — PaddleOCR / RapidOCR, Apache License 2.0")
            appendLine()
            appendLine("完整许可文本随应用附带于 assets/licenses/ 目录。")
        }
        val tv = TextView(this).apply {
            text = content
            textSize = 13f
            setLineSpacing(0f, 1.25f)
            setPadding(dp(20f), dp(12f), dp(20f), dp(12f))
            movementMethod = ScrollingMovementMethod()
        }
        val scroll = android.widget.ScrollView(this).apply { addView(tv) }
        MaterialAlertDialogBuilder(this)
            .setTitle("开源许可与模型声明")
            .setView(scroll)
            .setPositiveButton("关闭", null)
            .show()
    }

    private fun dp(v: Float): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
