package tech.stpnk.weather.ui.map

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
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
                .build()
            val request = Request.Builder()
                .url(mapUrl)
                .header("User-Agent", YandexWebSource.USER_AGENT)
                .header("Accept", "text/html")
                .header("Accept-Language", "ru-RU,ru;q=0.9")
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
        val direct = extractTimelines(payload)
        if (direct != null) return frames(direct)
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
        return frames(timelines)
    }

    private fun frames(timelines: JsonObject): Map<WeatherMapLayer, List<YandexMapFrame>> {
        return WeatherMapLayer.entries.associateWith { layer ->
            (timelines[layer.timelineKey] as? JsonArray).orEmpty().mapNotNull { frame(layer, it as? JsonObject) }
        }.filterValues { it.isNotEmpty() }
    }

    private fun extractTimelines(payload: String): JsonObject? {
        val key = payload.indexOf("\"timelines\":")
        if (key < 0) return null
        val start = payload.indexOf('{', key + "\"timelines\":".length)
        if (start < 0) return null
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until payload.length) {
            val c = payload[i]
            if (inString) {
                if (escaped) escaped = false
                else if (c == '\\') escaped = true
                else if (c == '"') inString = false
            } else when (c) {
                '"' -> inString = true
                '{' -> depth++
                '}' -> if (--depth == 0) {
                    return runCatching { json.parseToJsonElement(payload.substring(start, i + 1)) as? JsonObject }.getOrNull()
                }
            }
        }
        return null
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
    @Volatile private var released = false
    @Volatile private var failedKey: String? = null
    @Volatile private var retryAfter = 0L
    private var mapViewRef = WeakReference<MapView>(null)

    fun bind(mapView: MapView) {
        mapViewRef = WeakReference(mapView)
    }

    fun release() {
        scope.cancel()
        synchronized(cache) {
            released = true
            cache.values.forEach { (_, bitmap) -> bitmap.recycle() }
            cache.clear()
        }
    }

    override fun draw(canvas: Canvas, projection: Projection) {
        val request = viewportRequest(projection.boundingBox) ?: return
        val key = request.key
        cache[key]?.let { (viewport, bitmap) -> drawBitmap(canvas, projection, viewport, bitmap) }
            ?: load(request)
    }

    private fun load(viewport: ViewportRequest) {
        if (released || loadingKey != null) return
        if (failedKey == viewport.key && System.currentTimeMillis() < retryAfter) return
        loadingKey = viewport.key
        scope.launch {
            val bitmap = runCatching { download(viewport) }.getOrNull()
            synchronized(cache) {
                if (released) {
                    bitmap?.recycle()
                } else if (bitmap != null) {
                    if (cache.size >= 4) cache.clear()
                    cache[viewport.key] = viewport to bitmap
                    failedKey = null
                } else {
                    failedKey = viewport.key
                    retryAfter = System.currentTimeMillis() + 5_000L
                }
            }
            loadingKey = null
            if (!released) mapViewRef.get()?.postDelayed(
                { mapViewRef.get()?.invalidate() }, if (bitmap == null) 5_000L else 0L,
            )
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
            val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
            return colorize(decoded, frame.layer)
        }
    }

    private fun colorize(source: Bitmap, layer: WeatherMapLayer): Bitmap {
        val width = source.width
        val height = source.height
        val pixels = IntArray(width * height)
        source.getPixels(pixels, 0, width, 0, 0, width, height)
        for (i in pixels.indices) {
            pixels[i] = WeatherRasterColor.color(layer, pixels[i])
        }
        return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888).also { source.recycle() }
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

/** Стопы и диапазоны соответствуют шкалам, опубликованным на карте Яндекс Погоды. */
internal object WeatherRasterColor {
    private val temperature = listOf(-40f to 0x170042, -30f to 0x430089, -23f to 0x1e00b8, -18f to 0x1919ff, -13f to 0x0066ff, -7f to 0x11bcfa, -2f to 0x4ee2ed, 0f to 0xc6f0ff, 4f to 0x00c45d, 9f to 0x529100, 14f to 0x9abf00, 20f to 0xede615, 25f to 0xf4ad33, 31f to 0xdd6e48, 36f to 0xb54e54, 40f to 0x802f4c)
    private val wind = listOf(0f to 0x7335d9, 3f to 0x2d7df4, 7f to 0x1cd060, 11f to 0xeeba1d, 17f to 0xe64f2b, 21f to 0xbc2d48, 30f to 0x38003f)
    private val pressure = listOf(525f to 0xfaf99b, 613f to 0xdded75, 678f to 0x6ccd69, 703f to 0x20ad97, 734f to 0x037dab, 755f to 0x2e2c91, 780f to 0x210c2c)
    private val snow = listOf(0f to 0x5b6b84, 1f to 0x37acff, 10f to 0x7fe0ff, 250f to 0xffffff, 500f to 0xffffff)

    fun color(layer: WeatherMapLayer, pixel: Int): Int {
        val alpha = pixel ushr 24 and 0xff
        if (layer == WeatherMapLayer.NOWCAST) {
            val red = pixel ushr 16 and 0xff
            val strength = alpha * red / (255f * 255f)
            return when {
                strength >= .625f -> 0xb44a698f.toInt()
                strength >= .375f -> 0xa5758fba.toInt()
                strength >= .0625f -> 0x969cb3d6.toInt()
                else -> 0
            }
        }
        if (alpha == 0) return 0
        val fraction = alpha / 255f
        val (value, palette) = when (layer) {
            WeatherMapLayer.TEMPERATURE -> (-40f + 80f * fraction) to temperature
            WeatherMapLayer.WIND -> (30f * fraction) to wind
            WeatherMapLayer.PRESSURE -> (300f + 500f * fraction) to pressure
            WeatherMapLayer.SNOW -> (-2.1f + 502.1f * fraction) to snow
            WeatherMapLayer.NOWCAST -> return 0
        }
        return 0xb0000000.toInt() or interpolate(value, palette)
    }

    private fun interpolate(value: Float, palette: List<Pair<Float, Int>>): Int {
        val upper = palette.indexOfFirst { value <= it.first }
        if (upper <= 0) return if (upper == 0) palette.first().second else palette.last().second
        val (loValue, loColor) = palette[upper - 1]
        val (hiValue, hiColor) = palette[upper]
        val t = ((value - loValue) / (hiValue - loValue)).coerceIn(0f, 1f)
        fun channel(shift: Int): Int {
            val lo = loColor shr shift and 255
            val hi = hiColor shr shift and 255
            return (lo + (hi - lo) * t).toInt().coerceIn(0, 255)
        }
        return (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
    }
}
