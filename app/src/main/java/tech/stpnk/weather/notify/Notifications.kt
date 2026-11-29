package tech.stpnk.weather.notify

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.IconCompat
import tech.stpnk.weather.Graph
import tech.stpnk.weather.MainActivity
import tech.stpnk.weather.R
import tech.stpnk.weather.domain.model.WeatherData
import tech.stpnk.weather.ui.conditionTextRu
import tech.stpnk.weather.ui.formatTemp
import tech.stpnk.weather.ui.formatWind
import tech.stpnk.weather.ui.weatherIconRes
import tech.stpnk.weather.ui.windDirectionRu
import tech.stpnk.weather.widget.WidgetRenderer
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Каналы уведомлений + «уведомление в шторке» (ongoing) + утреннее/вечернее. */
object Notifications {

    const val CHANNEL_SHADE = "weather_shade"
    const val CHANNEL_DAILY = "weather_daily"
    private const val SHADE_ID = 1001
    private const val DAILY_ID = 1002
    private const val EVENING_ID = 1003

    fun ensure(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_SHADE, "Уведомление в шторке", NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
            }
        )
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_DAILY, "Погода на сегодня и завтра", NotificationManager.IMPORTANCE_DEFAULT)
        )
    }

    /** Постоянное уведомление-виджет в шторке: обновляется будильником, без звука. */
    fun showShade(context: Context, data: WeatherData) {
        val intent = Intent(context, MainActivity::class.java)
        val pending = PendingIntent.getActivity(
            context, 1, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val weatherIcon = weatherIconRes(data.current?.condition, null, data.current?.daytime != false)
        val views = shadeViews(context, data, weatherIcon)
        val temp = formatTemp(data.current?.temperatureC)
        val condition = conditionTextRu(data.current?.condition) ?: "Погода"
        val notification = NotificationCompat.Builder(context, CHANNEL_SHADE)
            .setSmallIcon(statusIcon(formatTemp(data.current?.temperatureC, Graph.settings.load().tempUnit)))
            .setContentTitle("$temp · $condition")
            .setContentText(shadeSummary(data))
            .setCustomContentView(views)
            .setCustomBigContentView(views)
            .setStyle(NotificationCompat.DecoratedCustomViewStyle())
            .setContentIntent(pending)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .build()
        notify(context, SHADE_ID, notification)
    }

    private fun shadeViews(context: Context, data: WeatherData, weatherIcon: Int): RemoteViews =
        RemoteViews(context.packageName, R.layout.notification_shade).apply {
            setImageViewBitmap(R.id.shade_icon, weatherBitmap(context, weatherIcon, 50))
            setTextViewText(R.id.shade_temperature, formatTemp(data.current?.temperatureC))
            setTextViewText(R.id.shade_feels, "Ощущается как: ${formatTemp(data.current?.feelsLikeC)}")
            setTextViewText(R.id.shade_wind, "Ветер: ${formatWind(data.current?.windSpeedMs, tech.stpnk.weather.data.prefs.WindUnit.METERS_PER_SECOND)}" +
                (windDirectionRu(data.current?.windDirection)?.let { ", $it" } ?: ""))
            val time = Instant.ofEpochMilli(data.fetchedAt)
                .atZone(ZoneId.systemDefault())
                .format(DateTimeFormatter.ofPattern("HH:mm"))
            setTextViewText(R.id.shade_location_time, "${data.place?.city ?: "—"} · обновлено $time")
        }

    private fun shadeSummary(data: WeatherData): String =
        "Ощущается как ${formatTemp(data.current?.feelsLikeC)} · " +
            "Ветер ${formatWind(data.current?.windSpeedMs, tech.stpnk.weather.data.prefs.WindUnit.METERS_PER_SECOND)} · " +
            "${data.place?.city ?: "—"}"

    private fun weatherBitmap(context: Context, drawableRes: Int, sizeDp: Int): Bitmap {
        val size = (sizeDp * context.resources.displayMetrics.density).toInt()
        return Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).also { bitmap ->
            val drawable = requireNotNull(ContextCompat.getDrawable(context, drawableRes))
            drawable.setBounds(0, 0, size, size)
            drawable.draw(Canvas(bitmap))
        }
    }

    /** Крупная одноцветная температура для системной строки состояния. */
    private fun statusIcon(label: String): IconCompat {
        val size = 96
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        paint.textSize = 86f
        paint.textScaleX = (90f / paint.measureText(label)).coerceAtMost(1f)
        canvas.drawText(label, size / 2f, size / 2f - (paint.ascent() + paint.descent()) / 2f, paint)
        return IconCompat.createWithBitmap(bitmap)
    }

    /** Уведомление утром — на текущий день. */
    fun showMorning(context: Context, data: WeatherData) {
        val pending = PendingIntent.getActivity(
            context, 2, Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_DAILY)
            .setSmallIcon(weatherIconRes(data.current?.condition, null, true))
            .setContentTitle(WidgetRenderer.dailyTitle(data))
            .setContentText(WidgetRenderer.dailyText(data))
            .setStyle(NotificationCompat.BigTextStyle().bigText(WidgetRenderer.dailyText(data)))
            .setContentIntent(pending)
            .setAutoCancel(true)
            .build()
        notify(context, DAILY_ID, notification)
    }

    /** Уведомление вечером — на завтра. */
    fun showEvening(context: Context, data: WeatherData) {
        val pending = PendingIntent.getActivity(
            context, 3, Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_DAILY)
            .setSmallIcon(weatherIconRes(data.current?.condition, null, true))
            .setContentTitle(WidgetRenderer.eveningTitle(data))
            .setContentText(WidgetRenderer.eveningText(data))
            .setStyle(NotificationCompat.BigTextStyle().bigText(WidgetRenderer.eveningText(data)))
            .setContentIntent(pending)
            .setAutoCancel(true)
            .build()
        notify(context, EVENING_ID, notification)
    }

    fun cancelShade(context: Context) {
        runCatching {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            manager?.cancel(SHADE_ID)
        }
    }

    private fun notify(context: Context, id: Int, notification: android.app.Notification) {
        runCatching {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            manager?.notify(id, notification)
        }
    }
}
