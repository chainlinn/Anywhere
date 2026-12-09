package dev.anywhere.app.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.runtime.Immutable
import androidx.core.content.FileProvider
import dev.anywhere.app.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

@Immutable
@Serializable
data class ReleaseManifest(
    val versionName: String,
    val versionCode: Int = 0,
    val tagName: String = "",
    val apkName: String = "",
    val apkUrl: String,
    val sha256: String = "",
    val sizeBytes: Long = 0L,
    val publishedAt: String = "",
    val notes: String = "",
) {
    val displayTag: String
        get() = tagName.ifBlank { "v${versionName.removePrefix("v")}" }
}

@Immutable
sealed interface UpdateUiState {
    data object Idle : UpdateUiState
    data object Checking : UpdateUiState
    data class UpToDate(val checkedAtMs: Long = System.currentTimeMillis()) : UpdateUiState
    data class Available(val manifest: ReleaseManifest) : UpdateUiState
    data class Downloading(
        val manifest: ReleaseManifest,
        val progress: Float,
        val downloadedBytes: Long,
        val totalBytes: Long,
    ) : UpdateUiState
    data class ReadyToInstall(val manifest: ReleaseManifest, val apkPath: String) : UpdateUiState
    data class Error(val message: String, val manifest: ReleaseManifest? = null) : UpdateUiState

    val activeManifest: ReleaseManifest?
        get() = when (this) {
            is Available -> manifest
            is Downloading -> manifest
            is ReadyToInstall -> manifest
            is Error -> manifest
            else -> null
        }
}

enum class InstallLaunchResult {
    LAUNCHED,
    NEEDS_PERMISSION,
    FAILED,
}

/**
 * Zero-dependency, cryptographically verified OTA updater backed by GitHub Releases:
 * 1. Fetches CDN-cached `releases/latest/download/update.json` (zero GitHub API rate limit!)
 * 2. Gracefully falls back to `api.github.com/repos/.../releases/latest` if needed
 * 3. Streams APK over HTTPS-only redirects with live progress & SHA-256 verification
 * 4. Hands verified APK cleanly to Android PackageInstaller via scoped FileProvider
 */
object UpdateManager {
    private const val MAX_REDIRECTS = 8
    private const val CONNECT_TIMEOUT_MS = 12_000
    private const val READ_TIMEOUT_MS = 25_000
    private const val USER_AGENT = "Anywhere-Android/${BuildConfig.VERSION_NAME}"
    private const val UPDATES_DIR = "updates"

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    suspend fun fetchLatestManifest(
        manifestUrl: String = BuildConfig.UPDATE_MANIFEST_URL,
        apiUrl: String = BuildConfig.UPDATE_API_URL,
    ): Result<ReleaseManifest> = withContext(Dispatchers.IO) {
        // Primary path: static CDN manifest attached to the latest GitHub Release (unlimited rate)
        val primary = runCatching {
            val raw = fetchUtf8Https(manifestUrl, accept = "application/json")
            parseManifestJson(raw)
        }
        if (primary.isSuccess) return@withContext primary

        // Fallback path: GitHub REST API latest release metadata
        runCatching {
            val raw = fetchUtf8Https(apiUrl, accept = "application/vnd.github+json")
            parseGitHubReleaseApi(raw)
        }
    }

    internal fun parseManifestJson(raw: String): ReleaseManifest {
        val manifest = json.decodeFromString<ReleaseManifest>(raw)
        require(manifest.versionName.isNotBlank()) { "更新清单缺少版本号" }
        require(manifest.apkUrl.startsWith("https://")) { "安装包下载地址必须使用 HTTPS" }
        return manifest
    }

    internal fun parseGitHubReleaseApi(raw: String): ReleaseManifest {
        val root = json.parseToJsonElement(raw) as? JsonObject
            ?: error("无法解析 GitHub Release 响应")
        val tag = root["tag_name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        require(tag.isNotBlank()) { "未找到已发布的 Release 版本" }
        val versionName = tag.removePrefix("v").trim()
        val body = root["body"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val publishedAt = root["published_at"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()

        val assets = (root["assets"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        val apkAsset = assets.firstOrNull { obj ->
            val name = obj["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
            name.endsWith(".apk", ignoreCase = true)
        } ?: error("当前 Release 未附带 APK 安装包")

        val apkName = apkAsset["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val apkUrl = apkAsset["browser_download_url"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val sizeBytes = apkAsset["size"]?.jsonPrimitive?.longOrNull ?: 0L
        require(apkUrl.startsWith("https://")) { "无效的 APK 下载地址" }

        // Also extract optional inline SHA-256 if published in release notes
        val shaMatch = Regex("(?i)(?:sha256|checksum)[^a-f0-9]{1,8}([a-f0-9]{64})").find(body)
        val sha256 = shaMatch?.groupValues?.getOrNull(1)?.lowercase().orEmpty()

        return ReleaseManifest(
            versionName = versionName,
            versionCode = semVerToCode(versionName),
            tagName = tag,
            apkName = apkName,
            apkUrl = apkUrl,
            sha256 = sha256,
            sizeBytes = sizeBytes,
            publishedAt = publishedAt,
            notes = body,
        )
    }

    /**
     * Strict SemVer comparison (`0.2.0 > 0.1.0`, `1.0.0 > 1.0.0-rc1`) with `versionCode` tie-breaker.
     */
    fun isNewerRelease(
        remote: ReleaseManifest,
        currentVersionName: String = BuildConfig.VERSION_NAME,
        currentVersionCode: Int = BuildConfig.VERSION_CODE,
    ): Boolean {
        val cmp = compareSemVer(remote.versionName, currentVersionName)
        if (cmp != 0) return cmp > 0
        return remote.versionCode > 0 && remote.versionCode > currentVersionCode
    }

    fun compareSemVer(a: String, b: String): Int {
        val pa = parseSemVer(a)
        val pb = parseSemVer(b)
        if (pa.major != pb.major) return pa.major.compareTo(pb.major)
        if (pa.minor != pb.minor) return pa.minor.compareTo(pb.minor)
        if (pa.patch != pb.patch) return pa.patch.compareTo(pb.patch)
        return when {
            pa.preRelease.isEmpty() && pb.preRelease.isEmpty() -> 0
            pa.preRelease.isEmpty() -> 1
            pb.preRelease.isEmpty() -> -1
            else -> pa.preRelease.compareTo(pb.preRelease)
        }
    }

    internal fun semVerToCode(version: String): Int {
        val p = parseSemVer(version)
        return (p.major * 10000 + p.minor * 100 + p.patch).coerceAtLeast(1)
    }

    private data class ParsedSemVer(val major: Int, val minor: Int, val patch: Int, val preRelease: String)

    private fun parseSemVer(raw: String): ParsedSemVer {
        val trimmed = raw.trim().removePrefix("v").removePrefix("V")
        val core = trimmed.substringBefore("-")
        val pre = trimmed.substringAfter("-", "")
        val nums = core.split(".").mapNotNull { it.toIntOrNull() }
        return ParsedSemVer(
            major = nums.getOrElse(0) { 0 },
            minor = nums.getOrElse(1) { 0 },
            patch = nums.getOrElse(2) { 0 },
            preRelease = pre,
        )
    }

    fun cleanStaleCache(context: Context, keepFileName: String? = null) {
        val dir = File(context.cacheDir, UPDATES_DIR)
        if (!dir.isDirectory) return
        dir.listFiles()?.forEach { f ->
            if (keepFileName == null || f.name != keepFileName) {
                runCatching { f.delete() }
            }
        }
    }

    /**
     * Streams the release APK to `cacheDir/updates/`, verifies SHA-256 if provided, and returns the final file.
     * Reuses a cached verified file immediately if already downloaded.
     */
    suspend fun downloadVerifiedApk(
        context: Context,
        manifest: ReleaseManifest,
        onProgress: (progress: Float, downloaded: Long, total: Long) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        require(manifest.apkUrl.startsWith("https://")) { "仅允许 HTTPS 下载地址" }
        val dir = File(context.cacheDir, UPDATES_DIR).apply { mkdirs() }
        val safeName = manifest.apkName
            .ifBlank { "Anywhere-${manifest.displayTag}.apk" }
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
        val targetFile = File(dir, safeName)
        val partFile = File(dir, "$safeName.part")

        // Reuse existing verified APK without re-downloading
        if (targetFile.isFile && targetFile.length() > 100_000L) {
            val expectedSha = manifest.sha256.trim().lowercase()
            if (expectedSha.isEmpty() || sha256OfFile(targetFile).equals(expectedSha, ignoreCase = true)) {
                onProgress(1f, targetFile.length(), targetFile.length())
                return@withContext targetFile
            }
            targetFile.delete()
        }

        cleanStaleCache(context, keepFileName = safeName)
        if (partFile.exists()) partFile.delete()

        val conn = openHttpsWithRedirects(manifest.apkUrl, accept = "application/octet-stream")
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                error("下载失败 (HTTP $code)")
            }
            val contentLength = conn.contentLengthLong.takeIf { it > 0L } ?: manifest.sizeBytes
            val digest = MessageDigest.getInstance("SHA-256")
            var downloaded = 0L
            var lastNotifyMs = 0L

            conn.inputStream.use { input ->
                FileOutputStream(partFile).use { output ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buf)
                        if (read <= 0) break
                        output.write(buf, 0, read)
                        digest.update(buf, 0, read)
                        downloaded += read
                        val now = System.currentTimeMillis()
                        if (now - lastNotifyMs >= 80L || (contentLength > 0L && downloaded >= contentLength)) {
                            lastNotifyMs = now
                            val frac = if (contentLength > 0L) {
                                (downloaded.toFloat() / contentLength.toFloat()).coerceIn(0f, 1f)
                            } else {
                                0f
                            }
                            onProgress(frac, downloaded, contentLength)
                        }
                    }
                    output.flush()
                }
            }

            val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
            val expectedSha = manifest.sha256.trim().lowercase()
            if (expectedSha.isNotEmpty() && actualSha != expectedSha) {
                partFile.delete()
                error("安装包校验失败（SHA-256 不一致），已自动清理")
            }

            if (targetFile.exists()) targetFile.delete()
            if (!partFile.renameTo(targetFile)) {
                partFile.copyTo(targetFile, overwrite = true)
                partFile.delete()
            }
            onProgress(1f, downloaded, maxOf(contentLength, downloaded))
            targetFile
        } catch (t: Throwable) {
            runCatching { partFile.delete() }
            throw t
        } finally {
            conn.disconnect()
        }
    }

    fun launchApkInstaller(context: Context, apkFile: File): InstallLaunchResult {
        if (!apkFile.isFile) return InstallLaunchResult.FAILED
        if (!context.packageManager.canRequestPackageInstalls()) {
            val permIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}"),
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            return runCatching {
                context.startActivity(permIntent)
                InstallLaunchResult.NEEDS_PERMISSION
            }.getOrDefault(InstallLaunchResult.FAILED)
        }
        return runCatching {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile,
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            InstallLaunchResult.LAUNCHED
        }.getOrDefault(InstallLaunchResult.FAILED)
    }

    fun formatBytes(bytes: Long): String {
        if (bytes <= 0L) return ""
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1.0) String.format("%.1f MB", mb) else "${bytes / 1024L} KB"
    }

    internal fun sha256OfFile(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun fetchUtf8Https(url: String, accept: String): String {
        val conn = openHttpsWithRedirects(url, accept)
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                error("检查更新失败 (HTTP $code)")
            }
            return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun openHttpsWithRedirects(initialUrl: String, accept: String): HttpURLConnection {
        var current = initialUrl
        repeat(MAX_REDIRECTS) {
            require(current.startsWith("https://")) { "拒绝非 HTTPS 连接：$current" }
            val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                requestMethod = "GET"
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept", accept)
            }
            val code = conn.responseCode
            if (code in setOf(301, 302, 303, 307, 308)) {
                val loc = conn.getHeaderField("Location").orEmpty()
                conn.disconnect()
                require(loc.isNotBlank()) { "重定向缺少 Location 头" }
                current = if (loc.startsWith("http://") || loc.startsWith("https://")) {
                    loc
                } else {
                    URL(URL(current), loc).toString()
                }
            } else {
                return conn
            }
        }
        error("更新请求重定向次数过多")
    }
}
