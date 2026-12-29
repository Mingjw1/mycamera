package com.mingjw.camera

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.mingjw.camera.core.SelectionPrefs
import com.mingjw.camera.core.physical.AuxCameraManager
import java.util.concurrent.Executors

/**
 * Test Hub home: a lightweight navigation centre with the five top-level entries. The detailed
 * configuration lives in CameraStudioActivity (Photo/Video), ComboExplorerActivity (HAL combos and
 * mandatory sweep), PhysicalMultiCameraActivity, StressLabActivity and DualCameraActivity.
 */
class SelectorActivity : AppCompatActivity() {

    private lateinit var cameraManager: CameraManager
    private lateinit var txtDeviceSummary: TextView
    private lateinit var txtCameraOverview: TextView
    private lateinit var txtAuxBanner: TextView
    private val prefs by lazy { SelectionPrefs(this) }
    private val io = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())

    private var auxGrantInProgress = false
    private var auxDialogLoading = false
    private var auxStatusSeq = 0
    private var lastAuxStatus: AuxCameraManager.AuxCameraStatus? = null
    private var auxRefreshRunnable: Runnable? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_selector)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        cameraManager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        txtDeviceSummary = findViewById(R.id.txt_hub_device_summary)
        txtCameraOverview = findViewById(R.id.txt_hub_camera_overview)
        txtAuxBanner = findViewById(R.id.txt_aux_banner)
        txtAuxBanner.setOnClickListener { showAuxUnlockDialog() }

        findViewById<ImageButton>(R.id.btn_legacy).setOnClickListener {
            startActivity(Intent(this, LegacySelectorActivity::class.java))
        }
        bindCard(R.id.card_camera_studio, R.id.btn_open_camera_studio) {
            startActivity(Intent(this, CameraStudioActivity::class.java))
        }
        bindCard(R.id.card_combo_explorer, R.id.btn_open_combo_explorer) {
            startActivity(Intent(this, ComboExplorerActivity::class.java))
        }
        bindCard(R.id.card_physical_multi, R.id.btn_open_physical_multi) {
            openPhysicalMultiCamera()
        }
        bindCard(R.id.card_stress_lab, R.id.btn_open_stress_lab) {
            startActivity(Intent(this, StressLabActivity::class.java))
        }
        bindCard(R.id.card_dual_camera, R.id.btn_open_dual_camera) {
            startActivity(Intent(this, DualCameraActivity::class.java))
        }

        if (hasCameraPermission()) loadDeviceSummary()
        else ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), 200)
    }

    private fun bindCard(cardId: Int, buttonId: Int, action: () -> Unit) {
        findViewById<View>(cardId).setOnClickListener { action() }
        findViewById<View>(buttonId).setOnClickListener { action() }
    }

    private fun openPhysicalMultiCamera() {
        val cameraIds = try {
            cameraManager.cameraIdList.toList()
        } catch (e: Exception) {
            emptyList()
        }
        val saved = prefs.lastCameraId?.takeIf { it in cameraIds }
        val targetId = saved ?: cameraIds.firstOrNull() ?: "0"
        startActivity(Intent(this, PhysicalMultiCameraActivity::class.java).apply {
            putExtra(PhysicalMultiCameraActivity.EXTRA_CAMERA_ID, targetId)
        })
    }

    private fun hasCameraPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun loadDeviceSummary() {
        val device = listOfNotNull(Build.MANUFACTURER?.takeIf { it.isNotBlank() }, Build.MODEL?.takeIf { it.isNotBlank() })
            .joinToString(" ").ifBlank { "Android device" }
        try {
            val cameraIds = cameraManager.cameraIdList.toList()
            if (cameraIds.isEmpty()) {
                txtDeviceSummary.text = "$device · no cameras reported"
                txtCameraOverview.text = "Camera2 hardware: unavailable"
                return
            }
            var maxLevel = CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY
            val parts = cameraIds.map { id ->
                val c = cameraManager.getCameraCharacteristics(id)
                val level = c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
                    ?: CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY
                if (levelRank(level) > levelRank(maxLevel)) maxLevel = level
                val facing = when (c.get(CameraCharacteristics.LENS_FACING)) {
                    CameraCharacteristics.LENS_FACING_FRONT -> "FRONT"
                    CameraCharacteristics.LENS_FACING_BACK -> "BACK"
                    CameraCharacteristics.LENS_FACING_EXTERNAL -> "EXTERNAL"
                    else -> "UNKNOWN"
                }
                "ID:$id $facing/${levelLabel(level)}"
            }
            val saved = prefs.lastCameraId?.takeIf { it in cameraIds } ?: cameraIds.first()
            txtDeviceSummary.text = "$device · ${cameraIds.size} camera(s) · Max HAL: ${levelLabel(maxLevel)} · Last used: ID $saved"
            txtCameraOverview.text = parts.joinToString("  ·  ")
        } catch (e: Exception) {
            txtDeviceSummary.text = "$device · camera info unavailable"
            txtCameraOverview.text = "Camera2 hardware: ${e.message ?: "error"}"
        }
    }

    private fun levelRank(level: Int): Int = when (level) {
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> 3
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> 2
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> 1
        else -> 0
    }

    private fun levelLabel(level: Int): String = when (level) {
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
        else -> "UNKNOWN"
    }

    override fun onResume() {
        super.onResume()
        refreshAuxStatus()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 200 && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            loadDeviceSummary()
        } else if (requestCode == 200) {
            txtDeviceSummary.text = "Camera permission not granted — open a module to grant it when prompted."
            Toast.makeText(this, "Camera permission is required for camera modules.", Toast.LENGTH_SHORT).show()
        }
        refreshAuxStatus()
    }

    override fun onDestroy() {
        auxStatusSeq++
        auxRefreshRunnable?.let { ui.removeCallbacks(it) }
        io.shutdownNow()
        super.onDestroy()
    }

    // ---------- AUX camera whitelist ----------

    private fun refreshAuxStatus() {
        if (auxGrantInProgress || !::txtAuxBanner.isInitialized) return
        val seq = ++auxStatusSeq
        io.execute {
            val status = AuxCameraManager.queryAuxStatus(this, cameraManager)
            ui.post {
                if (seq != auxStatusSeq || isFinishing || isDestroyed) return@post
                lastAuxStatus = status
                applyAuxStatus(status)
            }
        }
    }

    private fun applyAuxStatus(status: AuxCameraManager.AuxCameraStatus) {
        when {
            status.inAuxWhitelist -> setAuxBanner(
                "✅ AUX 辅摄已公开 · 可访问全部物理摄",
                0xFF00E676.toInt(),
                R.drawable.bg_aux_banner_ok
            )
            !status.cameraListReadable -> setAuxBanner(
                "⏳ 等待相机权限以检测 AUX 辅摄状态…",
                0xFF80D8FF.toInt(),
                R.drawable.bg_aux_banner_busy
            )
            status.hiddenPhysicalIds.isNotEmpty() -> setAuxBanner(
                "⚠️ 辅摄未公开 (点击一键 Root 解锁)",
                0xFFFFB300.toInt(),
                R.drawable.bg_aux_banner_warn
            )
            else -> setAuxBanner(
                "✅ AUX 辅摄已公开 · 可访问全部物理摄",
                0xFF00E676.toInt(),
                R.drawable.bg_aux_banner_ok
            )
        }
    }

    private fun setAuxBanner(message: String, color: Int, backgroundRes: Int) {
        txtAuxBanner.text = message
        txtAuxBanner.setTextColor(color)
        txtAuxBanner.setBackgroundResource(backgroundRes)
    }

    private fun showAuxUnlockDialog() {
        if (auxGrantInProgress || auxDialogLoading || !::txtAuxBanner.isInitialized) return
        auxDialogLoading = true
        val appPkg = packageName
        val statusSnapshot = lastAuxStatus
        io.execute {
            val plans = runCatching { AuxCameraManager.getAuxPropPlan(appPkg) }.getOrElse { emptyList() }
            val backupExists = AuxCameraManager.hasBackup(this)
            ui.post {
                auxDialogLoading = false
                if (isFinishing || isDestroyed) return@post
                if (plans.isEmpty()) {
                    Toast.makeText(this, "❌ 无法读取 AUX 属性，请稍后重试", Toast.LENGTH_LONG).show()
                    return@post
                }
                showAuxUnlockDialog(plans, backupExists, statusSnapshot)
            }
        }
    }

    private fun showAuxUnlockDialog(
        plans: List<AuxCameraManager.AuxPropPlan>,
        backupExists: Boolean,
        status: AuxCameraManager.AuxCameraStatus?
    ) {
        val hiddenIds = status?.hiddenPhysicalIds.orEmpty()
        val message = buildString {
            append("应用包名：").append(packageName).append('\n')
            if (hiddenIds.isNotEmpty()) {
                append("检测到隐藏物理摄：").append(hiddenIds.joinToString(", ")).append('\n')
            }
            append("将安全写入以下系统属性（每项 ≤ ").append(AuxCameraManager.MAX_PROP_LENGTH).append(" 字符）：\n\n")
            plans.forEach { plan ->
                append(plan.key).append('\n')
                append("→ ").append(plan.safeValue).append(" [").append(plan.safeValue.length).append("/")
                    .append(AuxCameraManager.MAX_PROP_LENGTH).append("]\n\n")
            }
            append("写入前会自动备份原始值，随后执行 ")
                .append("pkill -f cameraserver || killall cameraserver")
                .append(" 使白名单立即生效。")
        }

        val builder = AlertDialog.Builder(this)
            .setTitle("一键 Root 解锁 AUX 辅摄")
            .setMessage(message)
            .setPositiveButton("确认写入 (Root)") { _, _ -> performAuxGrant() }
            .setNegativeButton("取消", null)

        if (backupExists) {
            builder.setNeutralButton("恢复原厂值") { _, _ -> performAuxRestore() }
        } else {
            builder.setNeutralButton("复制 ADB 命令") { _, _ ->
                val adbCmd = AuxCameraManager.buildAdbShellCommand(this)
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("ADB Command", adbCmd))
                Toast.makeText(this, "✅ 已复制 ADB 命令到剪贴板，可在电脑终端粘贴执行", Toast.LENGTH_LONG).show()
            }
        }
        builder.show()
    }

    private fun showAdbRootRequiredDialog(errorMessage: String?) {
        val adbCmd = AuxCameraManager.buildAdbShellCommand(this)
        val message = buildString {
            append("手机内部直接执行提权失败（userdebug 固件限制应用内部运行 su，或未授予 Root 权限）。\n\n")
            append("💡 解决方案（连着电脑 ADB 直接生效）：\n")
            append("请将手机连接电脑，并在电脑终端执行以下命令（已自动完成 91 字符安全精简与重启）：\n\n")
            append(adbCmd)
            append("\n\n或者在代码库根目录下直接运行脚本：\n")
            append("• Windows: enable_aux_cameras.bat\n")
            append("• Mac/Linux: ./enable_aux_cameras.sh\n\n")
            if (!errorMessage.isNullOrBlank()) {
                append("（底层报错: ").append(errorMessage.take(120)).append("）")
            }
        }

        AlertDialog.Builder(this)
            .setTitle("🔌 需连接 ADB 并具有 Root 权限")
            .setMessage(message)
            .setPositiveButton("📋 复制 ADB 命令") { _, _ ->
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("ADB Command", adbCmd))
                Toast.makeText(this, "✅ 已复制 ADB 命令到剪贴板，可在电脑终端粘贴执行", Toast.LENGTH_LONG).show()
                refreshAuxStatus()
            }
            .setNegativeButton("我知道了") { _, _ ->
                refreshAuxStatus()
            }
            .show()
    }

    private fun performAuxGrant() {
        if (auxGrantInProgress) return
        auxGrantInProgress = true
        auxStatusSeq++
        setAuxBanner(
            "⏳ 正在请求 Root 权限并写入 AUX 白名单…",
            0xFF80D8FF.toInt(),
            R.drawable.bg_aux_banner_busy
        )
        io.execute {
            val result = AuxCameraManager.grantAuxWithRoot(this)
            ui.post {
                auxGrantInProgress = false
                if (isFinishing || isDestroyed) return@post
                result.fold(
                    onSuccess = {
                        Toast.makeText(
                            this,
                            "✅ AUX 白名单写入成功，正在等待 cameraserver 重启并刷新…",
                            Toast.LENGTH_LONG
                        ).show()
                        setAuxBanner(
                            "⏳ cameraserver 正在重启，准备刷新相机列表…",
                            0xFF80D8FF.toInt(),
                            R.drawable.bg_aux_banner_busy
                        )
                        scheduleRefreshAfterAux(attempt = 0, delayMs = 1000L)
                    },
                    onFailure = { error ->
                        showAdbRootRequiredDialog(error.message ?: error.javaClass.simpleName)
                    }
                )
            }
        }
    }

    private fun performAuxRestore() {
        if (auxGrantInProgress) return
        auxGrantInProgress = true
        auxStatusSeq++
        setAuxBanner(
            "⏳ 正在恢复原始 AUX 属性…",
            0xFF80D8FF.toInt(),
            R.drawable.bg_aux_banner_busy
        )
        io.execute {
            val result = AuxCameraManager.restoreOriginalAux(this)
            ui.post {
                auxGrantInProgress = false
                if (isFinishing || isDestroyed) return@post
                result.fold(
                    onSuccess = {
                        Toast.makeText(
                            this,
                            "✅ 已恢复原厂 AUX 属性，正在等待 cameraserver 重启并刷新…",
                            Toast.LENGTH_LONG
                        ).show()
                        setAuxBanner(
                            "⏳ cameraserver 正在重启，准备刷新相机列表…",
                            0xFF80D8FF.toInt(),
                            R.drawable.bg_aux_banner_busy
                        )
                        scheduleRefreshAfterAux(attempt = 0, delayMs = 1000L)
                    },
                    onFailure = { error ->
                        Toast.makeText(
                            this,
                            "❌ 恢复原厂属性失败: ${error.message ?: error.javaClass.simpleName}",
                            Toast.LENGTH_LONG
                        ).show()
                        refreshAuxStatus()
                    }
                )
            }
        }
    }

    private fun scheduleRefreshAfterAux(attempt: Int, delayMs: Long) {
        auxRefreshRunnable?.let { ui.removeCallbacks(it) }
        val runnable = Runnable {
            auxRefreshRunnable = null
            refreshAfterAuxChange(attempt)
        }
        auxRefreshRunnable = runnable
        ui.postDelayed(runnable, delayMs)
    }

    private fun refreshAfterAuxChange(attempt: Int) {
        if (isFinishing || isDestroyed) return
        try {
            if (hasCameraPermission()) {
                cameraManager.cameraIdList
                loadDeviceSummary()
            }
            refreshAuxStatus()
        } catch (e: Exception) {
            if (attempt < 5) {
                scheduleRefreshAfterAux(attempt + 1, 700L)
            } else {
                Toast.makeText(
                    this,
                    "相机服务仍在重启，请稍后重试: ${e.message ?: e.javaClass.simpleName}",
                    Toast.LENGTH_LONG
                ).show()
                refreshAuxStatus()
            }
        }
    }
}
