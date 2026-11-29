package tech.stpnk.weather.ui.map

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.osmdroid.util.BoundingBox
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.Projection
import org.osmdroid.views.overlay.Overlay
import tech.stpnk.weather.data.yandex.FlightExtractor
import tech.stpnk.weather.data.yandex.YandexWebSource
import java.io.IOException
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import java.util.UUID
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** Типы карт, реально объявленные Яндекс Погодой в поле timelines. */
enum class WeatherMapLayer(val timelineKey: String, val title: String) {
    NOWCAST("nowcast", "Осадки"),
    TEMPERATURE("temperature", "Температура"),
    WIND("wind", "Ветер"),
    PRESSURE("pressure", "Давление"),
    SNOW("snow", "Снег"),
}

data class YandexMapFrame(
    val layer: WeatherMapLayer,
    val baseUrl: String,
    val time: Long,
    val generationTime: Long,
    val suffix: String,
    val lonMin: Double,
    val lonMax: Double,
    val latMin: Double,
    val latMax: Double,
    val lonResolution: Double,
    val latResolution: Double,
)

/** Загружает метаданные кадров непосредственно из RSC-ответа карты Яндекс Погоды. */
object YandexMapFeed {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun frames(
        client: OkHttpClient,
        cityUrl: String,
        lat: Double,
        lon: Double,
    ): Map<WeatherMapLayer, List<YandexMapFrame>> = withContext(Dispatchers.IO) {
        runCatching {
            val city = cityUrl.toHttpUrl()
            val mapUrl = city.newBuilder()
                .query(null)
                .addPathSegment("maps")
                .addPathSegment("nowcast")
                .addQueryParameter("via", "mnc")
                .addQueryParameter("lat", lat.toString())
                .addQueryParameter("lon", lon.toString())
                .addQueryParameter("_rsc", UUID.randomUUID().toString().replace("-", ""))
                .build()
            val request = Request.Builder()
                .url(mapUrl)
                .header("User-Agent", YandexWebSource.USER_AGENT)
                .header("Accept", "text/x-component")
                .header("Accept-Language", "ru-RU,ru;q=0.9")
                .header("RSC", "1")
                .header("Next-Url", city.encodedPath)
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw IOException("HTTP ${response.code} для карты Яндекс Погоды")
                val body = response.body?.string().orEmpty()
                // RSC приходит уже готовым flight-потоком. Для обычной HTML-страницы
                // оставляем прежнее извлечение из self.__next_f.push.
                val payload = FlightExtractor.extract(body).ifBlank { body }
                MapTimelineParser(json).parse(payload)
            }
        }.getOrDefault(emptyMap())
    }
}

/** Упрощённый resolver Flight-ссылок, выделяющий только поле timelines. */
@VisibleForTesting
internal class MapTimelineParser(private val json: Json = Json { ignoreUnknownKeys = true }) {
    fun parse(payload: String): Map<WeatherMapLayer, List<YandexMapFrame>> {
        val rows = linkedMapOf<String, JsonElement>()
        payload.lineSequence().forEach { line ->
            val separator = line.indexOf(':')
            if (separator <= 0) return@forEach
            val key = line.substring(0, separator)
            if (!key.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) return@forEach
            runCatching { json.parseToJsonElement(line.substring(separator + 1)) }
                .getOrNull()
                ?.let { rows[key] = it }
        }
        val resolved = rows.values.map { resolve(it, rows) }
        val timelines = resolved.firstNotNullOfOrNull { findTimelines(it) } ?: return emptyMap()
        return WeatherMapLayer.entries.associateWith { layer ->
            (timelines[layer.timelineKey] as? JsonArray).orEmpty().mapNotNull { frame(layer, it as? JsonObject) }
        }.filterValues { it.isNotEmpty() }
    }

    private fun resolve(node: JsonElement, rows: Map<String, JsonElement>, depth: Int = 0): JsonElement {
        if (depth > 12) return node
        return when (node) {
            is JsonPrimitive -> {
                if (!node.isString) return node
                val content = node.content
                val key = content.removePrefix("\$L").removePrefix("\$")
                    .takeIf { content.startsWith('$') && it.isNotEmpty() && it.all { ch -> ch.isDigit() || ch.lowercaseChar() in 'a'..'f' } }
                rows[key]?.let { resolve(it, rows, depth + 1) } ?: node
            }
            is JsonArray -> JsonArray(node.map { resolve(it, rows, depth + 1) })
            is JsonObject -> JsonObject(node.mapValues { resolve(it.value, rows, depth + 1) })
        }
    }

    private fun findTimelines(node: JsonElement): JsonObject? = when (node) {
        is JsonObject -> node["timelines"] as? JsonObject ?: node.values.firstNotNullOfOrNull(::findTimelines)
        is JsonArray -> node.firstNotNullOfOrNull(::findTimelines)
        else -> null
    }

    private fun frame(layer: WeatherMapLayer, raw: JsonObject?): YandexMapFrame? {
        raw ?: return null
        val baseUrl = raw.string("baseUrl") ?: return null
        val time = raw.long("time") ?: return null
        val generationTime = raw.long("genTime") ?: return null
        val resolution = raw["resolution"] as? JsonArray ?: return null
        val dimensions = raw["dimensions"] as? JsonArray ?: return null
        val lon = dimensions.getOrNull(0).numbers() ?: return null
        val lat = dimensions.getOrNull(1).numbers() ?: return null
        val step = resolution.numbers() ?: return null
        if (lon.size < 2 || lat.size < 2 || step.size < 2 || step.any { it <= 0.0 }) return null
        return YandexMapFrame(
            layer = layer,
            baseUrl = baseUrl,
            time = time,
            generationTime = generationTime,
            suffix = raw.string("suffix").orEmpty(),
            lonMin = lon[0], lonMax = lon[1], latMin = lat[0], latMax = lat[1],
            lonResolution = step[0], latResolution = step[1],
        )
    }

    private fun JsonElement?.numbers(): List<Double>? = (this as? JsonArray)?.mapNotNull {
        it.jsonPrimitive.doubleOrNull
    }?.takeIf { it.size >= 2 }

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.content?.toLongOrNull()
}

/** PNG-слой, который запрашивает фрагмент растровой сетки Яндекс Погоды для видимой области. */
class YandexWeatherOverlay(
    private val client: OkHttpClient,
    private val frame: YandexMapFrame,
) : Overlay() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cache = ConcurrentHashMap<String, Pair<ViewportRequest, Bitmap>>()
    @Volatile private var loadingKey: String? = null
    private var mapViewRef = WeakReference<MapView>(null)

    fun bind(mapView: MapView) {
        mapViewRef = WeakReference(mapView)
    }

    fun release() {
        scope.cancel()
        cache.values.forEach { (_, bitmap) -> bitmap.recycle() }
        cache.clear()
    }

    override fun draw(canvas: Canvas, projection: Projection) {
        val request = viewportRequest(projection.boundingBox) ?: return
        val key = request.key
        cache[key]?.let { (viewport, bitmap) -> drawBitmap(canvas, projection, viewport, bitmap) }
            ?: load(request)
    }

    private fun load(viewport: ViewportRequest) {
        if (loadingKey == viewport.key) return
        loadingKey = viewport.key
        scope.launch {
            val bitmap = runCatching { download(viewport) }.getOrNull()
            if (bitmap != null) cache[viewport.key] = viewport to bitmap
            loadingKey = null
            mapViewRef.get()?.post { mapViewRef.get()?.invalidate() }
        }
    }

    private fun download(viewport: ViewportRequest): Bitmap? {
        val endpoint = if (frame.layer == WeatherMapLayer.NOWCAST) "new_encoded_tile" else "raw-tile"
        val prefix = if (frame.layer == WeatherMapLayer.NOWCAST) "region=default&" else ""
        val downsample = if (frame.layer == WeatherMapLayer.NOWCAST) "&downsample=1" else ""
        val suffix = frame.suffix.takeIf { it.isNotBlank() }?.plus("&") ?: ""
        val url = "${frame.baseUrl.trimEnd('/')}/$endpoint?${prefix}${suffix}" +
            "x=${viewport.x}&y=${viewport.y}&w=${viewport.width}&h=${viewport.height}" +
            "${downsample}&for_date=${frame.time}&${if (frame.layer == WeatherMapLayer.NOWCAST) "nowcast_gen_time" else "gen_time"}=${frame.generationTime}"
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", YandexWebSource.USER_AGENT)
            .header("Origin", "https://yandex.ru")
            .header("Referer", "https://yandex.ru/pogoda/")
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return null
            val bytes = response.body?.bytes() ?: return null
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        }
    }

    private fun drawBitmap(canvas: Canvas, projection: Projection, viewport: ViewportRequest, bitmap: Bitmap) {
        val topLeft = projection.toPixels(GeoPoint(viewport.north, viewport.west), null)
        val bottomRight = projection.toPixels(GeoPoint(viewport.south, viewport.east), null)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(bitmap, null, android.graphics.Rect(topLeft.x, topLeft.y, bottomRight.x, bottomRight.y), paint)
    }

    override fun onDetach(mapView: MapView?) {
        release()
        super.onDetach(mapView)
    }

    private fun viewportRequest(box: BoundingBox): ViewportRequest? {
        val west = max(box.lonWest, frame.lonMin)
        val east = min(box.lonEast, frame.lonMax)
        val south = max(box.latSouth, frame.latMin)
        val north = min(box.latNorth, frame.latMax)
        if (west >= east || south >= north) return null

        val x = floor((west - frame.lonMin) / frame.lonResolution).toInt()
        val requestedWidth = max(1, ceil((east - west) / frame.lonResolution).toInt())
        val maxWidth = ceil((frame.lonMax - frame.lonMin) / frame.lonResolution).toInt()
        val width = min(requestedWidth, maxWidth - x)
        if (width <= 0) return null
        val y: Int
        val height: Int
        val maxHeight = ceil((frame.latMax - frame.latMin) / frame.latResolution).toInt()
        if (frame.layer == WeatherMapLayer.NOWCAST) {
            y = floor((south - frame.latMin) / frame.latResolution).toInt()
            height = min(max(1, ceil((north - south) / frame.latResolution).toInt()), maxHeight - y)
        } else {
            y = floor((frame.latMax - north) / frame.latResolution).toInt()
            height = min(max(1, ceil((north - south) / frame.latResolution).toInt()), maxHeight - y)
        }
        if (height <= 0) return null

        val tileWest = frame.lonMin + x * frame.lonResolution
        val tileEast = min(frame.lonMax, tileWest + width * frame.lonResolution)
        val (tileSouth, tileNorth) = if (frame.layer == WeatherMapLayer.NOWCAST) {
            val bottom = frame.latMin + y * frame.latResolution
            bottom to min(frame.latMax, bottom + height * frame.latResolution)
        } else {
            val top = frame.latMax - y * frame.latResolution
            max(frame.latMin, top - height * frame.latResolution) to top
        }
        return ViewportRequest(x, y, width, height, tileWest, tileEast, tileSouth, tileNorth)
    }

    private data class ViewportRequest(
        val x: Int,
        val y: Int,
        val width: Int,
        val height: Int,
        val west: Double,
        val east: Double,
        val south: Double,
        val north: Double,
    ) {
        val key: String = "$x:$y:$width:$height"
    }
}
