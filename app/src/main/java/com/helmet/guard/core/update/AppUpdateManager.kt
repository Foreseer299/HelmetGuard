package com.helmet.guard.core.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import com.helmet.guard.BuildConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

data class ReleaseUpdateInfo(
    val versionName: String,
    val versionCode: Int?,
    val notes: String,
    val apkUrls: List<String>,
    val sha256: String? = null,
    val sizeBytes: Long? = null,
    val sourceLabel: String
)

sealed interface UpdateUiState {
    data object Idle : UpdateUiState
    data object Checking : UpdateUiState
    data class Available(val info: ReleaseUpdateInfo) : UpdateUiState
    data class Downloading(val info: ReleaseUpdateInfo, val progressPercent: Int, val downloadedMb: Float, val totalMb: Float?) : UpdateUiState
    data class ReadyToInstall(val info: ReleaseUpdateInfo, val apkFile: File, val needsInstallPermission: Boolean) : UpdateUiState
    data class Error(val message: String, val info: ReleaseUpdateInfo? = null) : UpdateUiState
}

/**
 * Dual-source OTA APK updater supporting both the user's domain (helmetguard.seersgarden.top
 * or a custom server URL) and GitHub Releases, with SHA-256 verification and PackageInstaller handoff.
 */
class AppUpdateManager(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow<UpdateUiState>(UpdateUiState.Idle)
    val state: StateFlow<UpdateUiState> = _state.asStateFlow()

    private var dismissedVersionInSession: String? = null
    private var downloadJob: Job? = null

    companion object {
        const val DEFAULT_DOMAIN_FEED = "https://helmetguard.seersgarden.top/update/latest.json"
        const val GITHUB_LATEST_API = "https://api.github.com/repos/Foreseer299/HelmetGuard/releases/latest"

        fun isRemoteNewer(
            remoteVersionName: String,
            remoteVersionCode: Int?,
            localVersionName: String = BuildConfig.VERSION_NAME,
            localVersionCode: Int? = BuildConfig.VERSION_CODE
        ): Boolean {
            if (remoteVersionCode != null && localVersionCode != null && remoteVersionCode != localVersionCode) {
                return remoteVersionCode > localVersionCode
            }
            val cleanRemote = remoteVersionName.trim().removePrefix("v").removePrefix("V").substringBefore("-")
            val cleanLocal = localVersionName.trim().removePrefix("v").removePrefix("V").substringBefore("-")
            val rParts = cleanRemote.split(".").map { it.toIntOrNull() ?: 0 }
            val lParts = cleanLocal.split(".").map { it.toIntOrNull() ?: 0 }
            val maxLen = maxOf(rParts.size, lParts.size)
            for (i in 0 until maxLen) {
                val r = rParts.getOrElse(i) { 0 }
                val l = lParts.getOrElse(i) { 0 }
                if (r != l) return r > l
            }
            return false
        }
    }

    fun checkForUpdates(
        customFeedUrl: String = "",
        manual: Boolean = false,
        onResultMessage: ((String) -> Unit)? = null
    ) {
        val current = _state.value
        if (current is UpdateUiState.Checking || current is UpdateUiState.Downloading) return
        if (manual) _state.value = UpdateUiState.Checking
        scope.launch {
            val candidates = mutableListOf<ReleaseUpdateInfo>()
            val feeds = buildList {
                if (customFeedUrl.isNotBlank()) add(customFeedUrl.trim() to "自定义服务器")
                if (!customFeedUrl.trim().equals(DEFAULT_DOMAIN_FEED, ignoreCase = true)) {
                    add(DEFAULT_DOMAIN_FEED to "官方域名节点")
                }
            }
            for ((url, label) in feeds) {
                runCatching { fetchJsonManifest(url, label) }.getOrNull()?.let { candidates += it }
            }
            runCatching { fetchGitHubLatest() }.getOrNull()?.let { candidates += it }

            if (candidates.isEmpty()) {
                if (manual) {
                    _state.value = UpdateUiState.Idle
                    onResultMessage?.invoke("检查更新失败，请确认手机已联网后重试")
                }
                return@launch
            }

            // Pick the highest version among reachable sources, preferring domain feed URLs when tied.
            val best = candidates.sortedWith { a, b ->
                when {
                    isRemoteNewer(a.versionName, a.versionCode, b.versionName, b.versionCode) -> -1
                    isRemoteNewer(b.versionName, b.versionCode, a.versionName, a.versionCode) -> 1
                    else -> 0
                }
            }.first()

            if (isRemoteNewer(best.versionName, best.versionCode)) {
                if (!manual && dismissedVersionInSession == best.versionName) {
                    _state.value = UpdateUiState.Idle
                    return@launch
                }
                // Merge APK URLs across matching versions so domain + GitHub act as mutual fallbacks.
                val mergedUrls = candidates
                    .filter { it.versionName.removePrefix("v") == best.versionName.removePrefix("v") }
                    .flatMap { it.apkUrls }
                    .distinct()
                _state.value = UpdateUiState.Available(best.copy(apkUrls = mergedUrls.ifEmpty { best.apkUrls }))
            } else {
                _state.value = UpdateUiState.Idle
                if (manual) {
                    onResultMessage?.invoke("当前已是最新版本（v${BuildConfig.VERSION_NAME}）")
                }
            }
        }
    }

    fun dismissForSession() {
        val cur = _state.value
        if (cur is UpdateUiState.Available) dismissedVersionInSession = cur.info.versionName
        if (cur !is UpdateUiState.Downloading) _state.value = UpdateUiState.Idle
    }

    fun cancelDownload() {
        downloadJob?.cancel()
        downloadJob = null
        _state.value = UpdateUiState.Idle
    }

    fun downloadAndInstall(info: ReleaseUpdateInfo) {
        if (_state.value is UpdateUiState.Downloading) return
        downloadJob = scope.launch {
            val updatesDir = File(context.cacheDir, "updates").apply {
                mkdirs()
                listFiles()?.forEach { old -> runCatching { old.delete() } }
            }
            val targetFile = File(updatesDir, "HelmetGuard-${info.versionName.removePrefix("v")}.apk")
            var lastError = "下载失败"

            for (apkUrl in info.apkUrls) {
                try {
                    _state.value = UpdateUiState.Downloading(info, 0, 0f, info.sizeBytes?.let { it / 1_048_576f })
                    downloadFileWithProgress(apkUrl, targetFile, info)
                    if (!info.sha256.isNullOrBlank()) {
                        val actualHash = sha256Hex(targetFile)
                        if (!actualHash.equals(info.sha256.trim(), ignoreCase = true)) {
                            targetFile.delete()
                            lastError = "安装包校验不匹配，已拦截损坏文件"
                            continue
                        }
                    }
                    val canInstall = context.packageManager.canRequestPackageInstalls()
                    _state.value = UpdateUiState.ReadyToInstall(info, targetFile, needsInstallPermission = !canInstall)
                    if (canInstall) {
                        withContext(Dispatchers.Main) { launchPackageInstaller(targetFile) }
                    }
                    return@launch
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    targetFile.delete()
                    throw cancelled
                } catch (e: Exception) {
                    targetFile.delete()
                    lastError = e.message ?: "网络连接中断"
                }
            }
            _state.value = UpdateUiState.Error("更新包下载未完成：$lastError", info)
        }
    }

    fun resumePendingInstallIfPermitted() {
        val current = _state.value as? UpdateUiState.ReadyToInstall ?: return
        if (current.apkFile.exists() && context.packageManager.canRequestPackageInstalls()) {
            _state.value = UpdateUiState.Idle
            launchPackageInstaller(current.apkFile)
        }
    }

    fun openInstallPermissionSettings() {
        val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
    }

    fun launchPackageInstaller(apkFile: File) {
        if (!apkFile.exists()) return
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", apkFile)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
    }

    private fun fetchJsonManifest(feedUrl: String, sourceLabel: String): ReleaseUpdateInfo? {
        val text = httpGetText(feedUrl, connectTimeoutMs = 4_000, readTimeoutMs = 5_000)
        val obj = JSONObject(text)
        val versionName = obj.optString("versionName").ifBlank { obj.optString("tagName") }.removePrefix("v")
        if (versionName.isBlank()) return null
        val versionCode = obj.optInt("versionCode", -1).takeIf { it > 0 }
        val notes = obj.optString("notes", "性能优化与体验改进")
        val sha256 = obj.optString("sha256").takeIf { it.length == 64 }
        val sizeBytes = obj.optLong("sizeBytes", -1L).takeIf { it > 0 }
        val urls = buildList {
            obj.optString("apkUrl").takeIf { it.startsWith("http") }?.let { add(it) }
            val mirrors = obj.optJSONArray("mirrorUrls")
            if (mirrors != null) {
                for (i in 0 until mirrors.length()) {
                    mirrors.optString(i).takeIf { it.startsWith("http") }?.let { add(it) }
                }
            }
        }
        if (urls.isEmpty()) return null
        return ReleaseUpdateInfo(versionName, versionCode, notes, urls, sha256, sizeBytes, sourceLabel)
    }

    private fun fetchGitHubLatest(): ReleaseUpdateInfo? {
        val text = httpGetText(GITHUB_LATEST_API, connectTimeoutMs = 6_000, readTimeoutMs = 8_000)
        val obj = JSONObject(text)
        val tag = obj.optString("tag_name").removePrefix("v").trim()
        if (tag.isBlank()) return null
        val body = obj.optString("body", "").trim().ifBlank { "包含最新功能改进与问题修复" }
        val assets = obj.optJSONArray("assets") ?: return null
        var apkUrl: String? = null
        var apkSize: Long? = null
        var shaUrl: String? = null
        for (i in 0 until assets.length()) {
            val asset = assets.optJSONObject(i) ?: continue
            val name = asset.optString("name")
            val dl = asset.optString("browser_download_url")
            if (name.endsWith(".apk", ignoreCase = true) && dl.startsWith("http")) {
                apkUrl = dl
                apkSize = asset.optLong("size", -1L).takeIf { it > 0 }
            } else if (name.endsWith(".apk.sha256", ignoreCase = true) && dl.startsWith("http")) {
                shaUrl = dl
            }
        }
        val resolvedApk = apkUrl ?: return null
        val sha256 = shaUrl?.let {
            runCatching { httpGetText(it, 4_000, 4_000).trim().split(Regex("\\s+")).firstOrNull() }
                .getOrNull()?.takeIf { h -> h.length == 64 }
        }
        return ReleaseUpdateInfo(
            versionName = tag,
            versionCode = null,
            notes = body,
            apkUrls = listOf(resolvedApk),
            sha256 = sha256,
            sizeBytes = apkSize,
            sourceLabel = "GitHub Releases"
        )
    }

    private fun httpGetText(url: String, connectTimeoutMs: Int, readTimeoutMs: Int): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            instanceFollowRedirects = true
            setRequestProperty("Accept", "application/vnd.github+json, application/json")
            setRequestProperty("User-Agent", "HelmetGuard-Android/${BuildConfig.VERSION_NAME}")
        }
        try {
            if (conn.responseCode !in 200..299) error("HTTP ${conn.responseCode}")
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun downloadFileWithProgress(url: String, dest: File, info: ReleaseUpdateInfo) {
        var currentUrl = url
        var redirects = 0
        while (redirects < 6) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 20_000
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "HelmetGuard-Android/${BuildConfig.VERSION_NAME}")
            }
            val code = conn.responseCode
            if (code in listOf(301, 302, 303, 307, 308)) {
                val loc = conn.getHeaderField("Location") ?: error("重定向缺失")
                currentUrl = URL(URL(currentUrl), loc).toString()
                conn.disconnect()
                redirects++
                continue
            }
            try {
                if (code !in 200..299) error("HTTP $code")
                val total = conn.contentLengthLong.takeIf { it > 0 } ?: info.sizeBytes
                val totalMb = total?.let { it / 1_048_576f }
                var downloaded = 0L
                var lastEmitMs = 0L
                conn.inputStream.buffered(32 * 1024).use { input ->
                    dest.outputStream().buffered(32 * 1024).use { output ->
                        val buf = ByteArray(32 * 1024)
                        while (true) {
                            val read = input.read(buf)
                            if (read < 0) break
                            output.write(buf, 0, read)
                            downloaded += read
                            val now = System.currentTimeMillis()
                            if (now - lastEmitMs >= 120) {
                                lastEmitMs = now
                                val pct = if (total != null && total > 0) ((downloaded * 100L) / total).toInt().coerceIn(0, 99) else 0
                                _state.value = UpdateUiState.Downloading(info, pct, downloaded / 1_048_576f, totalMb)
                            }
                        }
                    }
                }
                _state.value = UpdateUiState.Downloading(info, 100, downloaded / 1_048_576f, totalMb)
                return
            } finally {
                conn.disconnect()
            }
        }
        error("重定向次数过多")
    }

    private fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered(64 * 1024).use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
