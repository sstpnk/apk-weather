package tech.stpnk.weather.ui.settings

import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.pm.PackageInfoCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import tech.stpnk.weather.Graph
import java.io.File
import java.security.MessageDigest

internal data class AppRelease(val version: String, val url: String, val digest: String?)

internal fun isNewerVersion(candidate: String, current: String): Boolean {
    fun parts(value: String): List<Int>? {
        val text = value.removePrefix("v")
        if (!text.matches(Regex("\\d+(\\.\\d+)*"))) return null
        return text.split('.').map { it.toIntOrNull() ?: return null }
    }
    val a = parts(candidate) ?: return false
    val b = parts(current) ?: return false
    for (i in 0 until maxOf(a.size, b.size)) {
        val comparison = (a.getOrElse(i) { 0 }).compareTo(b.getOrElse(i) { 0 })
        if (comparison != 0) return comparison > 0
    }
    return false
}

internal object AppUpdates {
    private const val REPO = "https://github.com/sstpnk/apk-weather/releases/download/"

    suspend fun latest(currentVersion: String): AppRelease? = withContext(Dispatchers.IO) {
        val request = Request.Builder().url("https://api.github.com/repos/sstpnk/apk-weather/releases/latest")
            .header("Accept", "application/vnd.github+json").header("User-Agent", "apk-weather").build()
        Graph.http.newCall(request).execute().use { response ->
            check(response.isSuccessful) { "GitHub: ошибка ${response.code}" }
            val release = JSONObject(response.body?.string() ?: error("Пустой ответ GitHub"))
            val version = release.getString("tag_name")
            if (!isNewerVersion(version, currentVersion)) return@withContext null
            val assets = release.getJSONArray("assets")
            val expectedName = "apk-weather-${version.removePrefix("v")}.apk"
            val asset = (0 until assets.length()).map { assets.getJSONObject(it) }
                .firstOrNull { it.optString("name") == expectedName }
                ?: error("В релизе нет установочного APK")
            val url = asset.getString("browser_download_url")
            check(url == "$REPO$version/$expectedName") { "Некорректная ссылка на APK" }
            AppRelease(version, url, asset.optString("digest").takeIf { it.startsWith("sha256:") }?.substringAfter(':'))
        }
    }

    @Suppress("DEPRECATION")
    suspend fun download(context: Context, release: AppRelease): File = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        val temporary = File(dir, "download.tmp")
        val apk = File(dir, "update.apk")
        try {
            val request = Request.Builder().url(release.url).header("User-Agent", "apk-weather").build()
            val hash = MessageDigest.getInstance("SHA-256")
            Graph.http.newCall(request).execute().use { response ->
                check(response.isSuccessful) { "Не удалось скачать APK: ${response.code}" }
                val body = response.body ?: error("Пустой APK")
                check(body.contentLength() <= 100L * 1024 * 1024) { "Слишком большой APK" }
                var total = 0L
                body.byteStream().use { input -> temporary.outputStream().use { output ->
                    val buffer = ByteArray(8192)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        check(total <= 100L * 1024 * 1024) { "Слишком большой APK" }
                        hash.update(buffer, 0, count)
                        output.write(buffer, 0, count)
                    }
                } }
            }
            val actualHash = hash.digest().joinToString("") { "%02x".format(it) }
            check(release.digest == null || actualHash.equals(release.digest, ignoreCase = true)) { "Контрольная сумма APK не совпадает" }
            val pm = context.packageManager
            val archive = pm.getPackageArchiveInfo(temporary.path, PackageManager.GET_SIGNATURES) ?: error("Некорректный APK")
            val installed = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
            check(archive.packageName == context.packageName && PackageInfoCompat.getLongVersionCode(archive) > PackageInfoCompat.getLongVersionCode(installed) &&
                archive.signatures?.toSet() == installed.signatures?.toSet() && !archive.signatures.isNullOrEmpty()) {
                "APK не подходит для обновления этого приложения"
            }
            check(temporary.renameTo(apk) || (temporary.copyTo(apk, overwrite = true).exists() && temporary.delete()))
            apk
        } finally {
            temporary.delete()
        }
    }
}
