package com.mingjw.camera.core.physical

import android.content.Context
import android.hardware.camera2.CameraManager
import android.os.Build
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Safely grants and restores the vendor AUX-camera package whitelist.
 *
 * Android's property service stores at most 91 ASCII bytes of value
 * (`PROPERTY_VALUE_MAX = 92`, including the trailing NUL). Every value produced here is therefore
 * length-checked before it can reach `setprop`.
 */
object AuxCameraManager {

    const val PROP_VENDOR_CAMERA_AUX_PACKAGELIST = "vendor.camera.aux.packagelist"
    const val PROP_PERSIST_VENDOR_CAMERA_AUX_PACKAGELIST = "persist.vendor.camera.aux.packagelist"
    const val PROP_CAMERA_AUX_PACKAGELIST = "camera.aux.packagelist"

    val AUX_PROP_KEYS: List<String> = listOf(
        PROP_VENDOR_CAMERA_AUX_PACKAGELIST,
        PROP_PERSIST_VENDOR_CAMERA_AUX_PACKAGELIST,
        PROP_CAMERA_AUX_PACKAGELIST
    )

    const val MAX_PROP_LENGTH = 91
    const val BACKUP_FILE_NAME = "aux_prop_backup.txt"
    const val FALLBACK_PROP_VALUE = "com.android.camera,com.mingjw.camera"

    private const val RESTART_CAMERASERVER_COMMAND = "pkill -f cameraserver || killall cameraserver"
    private const val ROOT_TIMEOUT_SECONDS = 20L
    private const val GETPROP_TIMEOUT_SECONDS = 3L

    private val SAFE_PACKAGE_TOKEN = Regex("^[A-Za-z0-9._-]+$")
    private val SAFE_PROP_KEY = Regex("^[A-Za-z0-9._-]+$")
    private val SAFE_PROP_VALUE = Regex("^[A-Za-z0-9._,-]+$")
    private val SYSTEM_CAMERA_HINTS = listOf("android.camera", "snapcam")

    data class AuxPropPlan(
        val key: String,
        val currentValue: String,
        val safeValue: String
    )

    data class AuxCameraStatus(
        val inAuxWhitelist: Boolean,
        val exposedCameraIds: List<String>,
        val hiddenPhysicalIds: List<String>,
        val cameraListReadable: Boolean
    ) {
        /** True when the app is already whitelisted, or every declared physical camera is exposed. */
        val isFullyExposed: Boolean
            get() = inAuxWhitelist || (cameraListReadable && hiddenPhysicalIds.isEmpty())
    }

    /**
     * Computes a `setprop`-safe AUX package list no longer than [MAX_PROP_LENGTH] characters.
     *
     * 1. If [myPkg] is already present in a valid, in-budget value, return that value unchanged.
     * 2. Otherwise append [myPkg] when the result fits in [MAX_PROP_LENGTH].
     * 3. Otherwise keep only key OEM camera packages (android.camera / snapcam) and [myPkg].
     * 4. If that is still too long, use [FALLBACK_PROP_VALUE].
     *
     * The result is guaranteed to be at most [MAX_PROP_LENGTH] characters for every input.
     */
    fun computeSafePropValue(currentValue: String, myPkg: String): String {
        val pkg = myPkg.trim()
        if (!isSafePackageToken(pkg)) return FALLBACK_PROP_VALUE

        val rawTokens = parsePackageTokens(currentValue)
        if (pkg in rawTokens &&
            currentValue.length <= MAX_PROP_LENGTH &&
            SAFE_PROP_VALUE.matches(currentValue)
        ) {
            return currentValue
        }

        val appendTokens = LinkedHashSet<String>().apply {
            addAll(rawTokens)
            add(pkg)
        }
        val appended = appendTokens.joinToString(",")
        if (appended.length <= MAX_PROP_LENGTH) return appended

        val prunedTokens = LinkedHashSet<String>()
        for (token in rawTokens) {
            if (token != pkg && isSystemCameraPackage(token)) {
                prunedTokens.add(token)
            }
        }
        prunedTokens.add(pkg)
        val pruned = prunedTokens.joinToString(",")
        if (pruned.length <= MAX_PROP_LENGTH) return pruned

        return FALLBACK_PROP_VALUE
    }

    /**
     * Reads a system property through the hidden `SystemProperties` API when available, falling
     * back to the `getprop` binary. Unsafe property names are rejected before invoking anything.
     */
    fun getProp(key: String): String {
        if (!SAFE_PROP_KEY.matches(key)) return ""

        val reflected: String? = try {
            val clazz = Class.forName("android.os.SystemProperties")
            val method = clazz.getMethod("get", String::class.java)
            method.invoke(null, key) as? String
        } catch (_: Throwable) {
            null
        }
        if (reflected != null) return reflected.trim()

        return try {
            runProcess(listOf("getprop", key), timeoutSeconds = GETPROP_TIMEOUT_SECONDS).trim()
        } catch (_: Exception) {
            ""
        }
    }

    /** Returns true when the current application package is present in any AUX whitelist prop. */
    fun isAppInAuxList(context: Context): Boolean {
        val pkg = context.packageName?.trim().orEmpty()
        if (!isSafePackageToken(pkg)) return false
        return AUX_PROP_KEYS.any { key -> pkg in parsePackageTokens(getProp(key)) }
    }

    /**
     * Inspects Camera2 exposure and compares it with declared `physicalCameraIds` to find physical
     * cameras that are still hidden from third-party apps.
     */
    fun queryAuxStatus(context: Context, cameraManager: CameraManager): AuxCameraStatus {
        val inWhitelist = isAppInAuxList(context)
        val cameraIdsResult = runCatching { cameraManager.cameraIdList.toList() }
        val exposed = cameraIdsResult.getOrNull().orEmpty()
        val readable = cameraIdsResult.isSuccess

        val declaredPhysical = LinkedHashSet<String>()
        if (readable && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            for (id in exposed) {
                val physicalIds = runCatching {
                    cameraManager.getCameraCharacteristics(id).physicalCameraIds
                }.getOrNull().orEmpty()
                declaredPhysical.addAll(physicalIds)
            }
        }

        val hidden = declaredPhysical.filter { it !in exposed }
        return AuxCameraStatus(
            inAuxWhitelist = inWhitelist,
            exposedCameraIds = exposed,
            hiddenPhysicalIds = hidden,
            cameraListReadable = readable
        )
    }

    /** Reads all three properties and computes the exact values a grant would write. */
    fun getAuxPropPlan(myPkg: String): List<AuxPropPlan> = AUX_PROP_KEYS.map { key ->
        val current = getProp(key)
        AuxPropPlan(key, current, computeSafePropValue(current, myPkg))
    }

    /**
     * Builds an ADB command line that a developer can paste into a PC terminal (with USB debugging)
     * to perform the exact same safe AUX whitelist write and cameraserver restart via ADB root.
     */
    fun buildAdbShellCommand(context: Context): String {
        val myPkg = context.packageName?.trim().orEmpty()
        val plans = getAuxPropPlan(myPkg)
        val setpropParts = plans.joinToString(" && ") { plan ->
            "setprop ${plan.key} ${plan.safeValue}"
        }
        return "adb root && adb shell \"$setpropParts && (pkill -f cameraserver || killall cameraserver)\""
    }

    /** Returns true when a factory-value backup is present in the app-private directory. */
    fun hasBackup(context: Context): Boolean = backupFile(context).let { it.isFile && it.length() > 0L }

    /**
     * Backs up the original values on first use, writes all three safe property values with root,
     * and restarts cameraserver so Camera HAL reloads the whitelist.
     */
    fun grantAuxWithRoot(context: Context): Result<String> = runCatching {
        val myPkg = context.packageName?.trim().orEmpty()
        require(isSafePackageToken(myPkg)) { "当前应用包名不合法，无法写入 AUX 白名单" }

        val originals = AUX_PROP_KEYS.associateWith { getProp(it) }
        ensureBackup(context, originals)

        val safeValues = AUX_PROP_KEYS.associateWith { key ->
            computeSafePropValue(originals.getValue(key), myPkg).also { value ->
                check(SAFE_PROP_VALUE.matches(value)) { "计算出的属性值未通过安全校验: $key" }
            }
        }

        val script = buildString {
            for (key in AUX_PROP_KEYS) {
                append("setprop ")
                append(shellQuote(validatePropKey(key)))
                append(' ')
                append(shellQuote(safeValues.getValue(key)))
                append(" || exit 1\n")
            }
            append(RESTART_CAMERASERVER_COMMAND)
            append('\n')
        }
        executePrivilegedScript(script)

        val summary = safeValues[PROP_VENDOR_CAMERA_AUX_PACKAGELIST].orEmpty()
        "AUX 白名单写入成功（${summary.length}/$MAX_PROP_LENGTH 字符），已重启 cameraserver。"
    }

    /**
     * Restores the first captured factory values from [BACKUP_FILE_NAME] and restarts
     * cameraserver. The backup file is removed only after the restore command succeeds.
     */
    fun restoreOriginalAux(context: Context): Result<String> = runCatching {
        val backup = readBackup(context)
        val script = buildString {
            for (key in AUX_PROP_KEYS) {
                val value = backup.getValue(key)
                validateBackupValue(key, value)
                append("setprop ")
                append(shellQuote(validatePropKey(key)))
                append(' ')
                append(shellQuote(value))
                append(" || exit 1\n")
            }
            append(RESTART_CAMERASERVER_COMMAND)
            append('\n')
        }
        executePrivilegedScript(script)
        backupFile(context).delete()
        "已恢复原始 AUX 属性并重启 cameraserver。"
    }

    /**
     * Executes the privileged shell script through LocalAdbClient (TCP 5555 loopback) first,
     * falling back to local `su` process when available.
     */
    private fun executePrivilegedScript(script: String): String {
        // 1. Try local loopback ADB client first (works directly on userdebug with TCP debugging enabled)
        val adbResult = LocalAdbClient.executeShell(script)
        if (adbResult.isSuccess) {
            return adbResult.getOrThrow()
        }

        // 2. Fall back to local `su` process (works on Magisk/KernelSU/APatch)
        val suResult = runCatching { runRootShell(script) }
        if (suResult.isSuccess) {
            return suResult.getOrThrow()
        }

        // 3. Both failed: provide detailed diagnosis
        val adbError = adbResult.exceptionOrNull()?.message ?: "未知错误"
        val suError = suResult.exceptionOrNull()?.message ?: "su 不可用"
        throw IllegalStateException("本地 ADB 执行失败: $adbError\nRoot su 执行失败: $suError")
    }

    private fun parsePackageTokens(value: String): List<String> =
        value.split(',')
            .map { it.trim() }
            .filter { isSafePackageToken(it) }
            .distinct()

    private fun isSafePackageToken(token: String): Boolean =
        token.isNotEmpty() && token.length <= MAX_PROP_LENGTH && SAFE_PACKAGE_TOKEN.matches(token)

    private fun isSystemCameraPackage(token: String): Boolean =
        SYSTEM_CAMERA_HINTS.any { hint -> token.contains(hint, ignoreCase = true) }

    private fun validatePropKey(key: String): String {
        require(SAFE_PROP_KEY.matches(key)) { "非法属性名: $key" }
        return key
    }

    private fun validateBackupValue(key: String, value: String) {
        require(value.length <= MAX_PROP_LENGTH) { "备份值超长: $key (${value.length})" }
        require(value.none { it == '\n' || it == '\r' || it == '\u0000' }) { "备份值包含非法字符: $key" }
    }

    private fun shellQuote(value: String): String =
        "'" + value.replace("'", "'\"'\"'") + "'"

    private fun backupFile(context: Context): File = File(context.filesDir, BACKUP_FILE_NAME)

    private fun ensureBackup(context: Context, originals: Map<String, String>) {
        val file = backupFile(context)
        if (file.isFile && file.length() > 0L) return

        val content = buildString {
            append("# Original AUX camera property values (key=value)\n")
            for (key in AUX_PROP_KEYS) {
                append(key).append('=').append(originals[key].orEmpty()).append('\n')
            }
        }
        file.parentFile?.mkdirs()
        val temp = File(file.parentFile, "$BACKUP_FILE_NAME.tmp")
        temp.writeText(content)
        if (!temp.renameTo(file)) {
            file.writeText(content)
            temp.delete()
        }
    }

    private fun readBackup(context: Context): Map<String, String> {
        val file = backupFile(context)
        check(file.isFile && file.length() > 0L) {
            "未找到原始属性备份（$BACKUP_FILE_NAME），无法恢复"
        }

        val values = mutableMapOf<String, String>()
        file.forEachLine { line ->
            if (line.isBlank() || line.startsWith("#")) return@forEachLine
            val separator = line.indexOf('=')
            if (separator <= 0) return@forEachLine
            val key = line.substring(0, separator).trim()
            if (key in AUX_PROP_KEYS) {
                values[key] = line.substring(separator + 1)
            }
        }

        val missing = AUX_PROP_KEYS.filter { it !in values }
        check(missing.isEmpty()) {
            "原始属性备份不完整，缺少: ${missing.joinToString()}"
        }
        return values
    }

    private fun runRootShell(script: String): String {
        val process = try {
            ProcessBuilder("su", "0", "sh")
                .redirectErrorStream(true)
                .start()
        } catch (e: IOException) {
            throw IllegalStateException("无法获取 Root 权限（su 不可用）: ${e.message}", e)
        }

        // Feeding the script through stdin keeps "cameraserver" out of su/sh argv, so
        // `pkill -f cameraserver` cannot match and terminate the shell that launched it.
        try {
            process.outputStream.bufferedWriter().use { writer ->
                writer.write(script)
                writer.write("exit\n")
            }
        } catch (_: IOException) {
            // The process may exit early; its exit code/output below provides the real diagnosis.
        }

        var output = ""
        val reader = Thread {
            output = runCatching {
                process.inputStream.bufferedReader().use { it.readText() }
            }.getOrDefault("")
        }.apply {
            isDaemon = true
            start()
        }

        val finished = try {
            process.waitFor(ROOT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            process.destroyForcibly()
            throw IllegalStateException("Root 命令执行被中断")
        }
        if (!finished) {
            process.destroyForcibly()
            reader.join(1_000L)
            throw IllegalStateException("Root 命令执行超时（${ROOT_TIMEOUT_SECONDS}s）")
        }
        reader.join(1_000L)

        val exitCode = process.exitValue()
        val trimmed = output.trim()
        if (exitCode != 0) {
            val detail = trimmed.ifBlank { "无输出" }.takeLast(600)
            throw IllegalStateException("Root 执行失败（exit=$exitCode）: $detail")
        }
        return trimmed
    }

    private fun runProcess(
        command: List<String>,
        timeoutSeconds: Long
    ): String {
        val process = ProcessBuilder(command)
            .redirectErrorStream(true)
            .start()

        var output = ""
        val reader = Thread {
            output = runCatching {
                process.inputStream.bufferedReader().use { it.readText() }
            }.getOrDefault("")
        }.apply {
            isDaemon = true
            start()
        }

        val finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            reader.join(1_000L)
            throw IllegalStateException("命令执行超时: ${command.firstOrNull().orEmpty()}")
        }
        reader.join(1_000L)
        if (process.exitValue() != 0) {
            throw IllegalStateException("命令执行失败: ${command.firstOrNull().orEmpty()}")
        }
        return output
    }
}