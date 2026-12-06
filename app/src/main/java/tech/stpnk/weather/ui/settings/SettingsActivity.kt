package tech.stpnk.weather.ui.settings

import android.os.Bundle
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.lifecycleScope
import androidx.core.content.FileProvider
import kotlinx.coroutines.launch
import tech.stpnk.weather.Graph
import tech.stpnk.weather.bg.AlarmScheduler
import tech.stpnk.weather.data.prefs.ThemeMode
import tech.stpnk.weather.data.repo.LoadOutcome
import tech.stpnk.weather.notify.Notifications
import tech.stpnk.weather.ui.theme.WeatherTheme
import tech.stpnk.weather.widget.WidgetRenderer
import java.io.File

class SettingsActivity : ComponentActivity() {

    private var pendingApk: File? = null
    private val installPermission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (packageManager.canRequestPackageInstalls()) pendingApk?.let(::openInstaller)
    }

    private fun openInstaller(apk: File) {
        if (!packageManager.canRequestPackageInstalls()) {
            pendingApk = apk
            installPermission.launch(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
            return
        }
        val uri = FileProvider.getUriForFile(this, "$packageName.updates", apk)
        startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val store = Graph.settings
        enableEdgeToEdge()
        setContent {
            var settings by remember { mutableStateOf(store.load()) }
            var updateMessage by remember { mutableStateOf<String?>(null) }
            var checking by remember { mutableStateOf(false) }
            val version = remember { packageManager.getPackageInfo(packageName, 0).versionName ?: "?" }
            val dark = when (settings.theme) {
                ThemeMode.SYSTEM -> isSystemInDarkTheme()
                ThemeMode.LIGHT -> false
                ThemeMode.DARK -> true
            }
            WeatherTheme(darkTheme = dark) {
                SettingsScreen(
                    settings = settings,
                    version = version,
                    onCheckUpdates = {
                        if (!checking) lifecycleScope.launch {
                            checking = true
                            updateMessage = "Проверяем обновления…"
                            try {
                                val release = AppUpdates.latest(version)
                                if (release == null) {
                                    updateMessage = "Установлена последняя версия."
                                } else {
                                    updateMessage = "Загружаем версию ${release.version}…"
                                    val apk = AppUpdates.download(this@SettingsActivity, release)
                                    updateMessage = null
                                    openInstaller(apk)
                                }
                            } catch (e: Exception) {
                                if (e is kotlinx.coroutines.CancellationException) throw e
                                updateMessage = e.message ?: "Не удалось проверить обновления."
                            } finally {
                                checking = false
                            }
                        }
                    },
                    onChange = { new ->
                        val old = settings
                        val themeChanged = new.theme != old.theme
                        store.save(new)
                        settings = new
                        // расписание будильников (интервал, время уведомлений) могло измениться
                        AlarmScheduler.scheduleAll(this)
                        // виджеты перерисовываем сразу (прозрачность/ч-б/смена источника)
                        WidgetRenderer.renderFromCache(this)
                        // «Уведомление в шторке»: включили — показываем сразу; выключили — снимаем
                        if (!old.shadeEnabled && new.shadeEnabled) {
                            val city = Graph.cities.selected()
                            val cached = Graph.cache.read("${city.url}|${new.weatherProvider}")
                                ?: Graph.cache.read("${city.url}|${old.weatherProvider}")
                            if (cached != null) {
                                Notifications.showShade(this, cached)
                            } else {
                                lifecycleScope.launch {
                                    val outcome = Graph.repository.load(city, new.weatherProvider, force = true, maxAgeMs = 0)
                                    val data = when (outcome) {
                                        is LoadOutcome.Fresh -> outcome.data
                                        is LoadOutcome.Stale -> outcome.data
                                        else -> null
                                    }
                                    if (data != null) Notifications.showShade(this@SettingsActivity, data)
                                }
                            }
                        }
                        if (old.shadeEnabled && !new.shadeEnabled) Notifications.cancelShade(this)
                        if (themeChanged) recreate()
                    },
                    onBack = { finish() },
                )
                updateMessage?.let { message ->
                    AlertDialog(
                        onDismissRequest = { if (!checking) updateMessage = null },
                        title = { Text("Обновление приложения") },
                        text = { Text(message) },
                        confirmButton = {
                            if (!checking) TextButton(onClick = { updateMessage = null }) { Text("Закрыть") }
                        },
                    )
                }
            }
        }
    }
}
