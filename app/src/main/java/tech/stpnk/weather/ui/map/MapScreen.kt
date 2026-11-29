package tech.stpnk.weather.ui.map

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Marker
import tech.stpnk.weather.Graph
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

/** Интерактивная карта и все погодные растровые слои Яндекс Погоды. */
@Composable
fun MapScreen(cityName: String, cityUrl: String, lat: Double, lon: Double, onBack: () -> Unit) {
    val context = LocalContext.current
    var timelines by remember(cityUrl, lat, lon) {
        mutableStateOf<Map<WeatherMapLayer, List<YandexMapFrame>>>(emptyMap())
    }
    androidx.compose.runtime.LaunchedEffect(cityUrl, lat, lon) {
        timelines = YandexMapFeed.frames(Graph.http, cityUrl, lat, lon)
    }
    var selectedLayer by remember { mutableStateOf(WeatherMapLayer.NOWCAST) }
    val frames = timelines[selectedLayer].orEmpty()
    var frameIndex by remember { mutableIntStateOf(0) }
    val activeFrame = frames.getOrNull(frameIndex)
    val frameLabel = activeFrame?.let {
        Instant.ofEpochSecond(it.time)
            .atZone(ZoneId.systemDefault())
            .format(DateTimeFormatter.ofPattern("HH:mm", Locale.forLanguageTag("ru")))
    }

    val mapView = remember(context, cityName, lat, lon) {
        configureOsmdroid(context)
        MapView(context).apply {
            setTileSource(YandexTileSource())
            setMultiTouchControls(true)
            setMinZoomLevel(MAP_MIN_ZOOM)
            setMaxZoomLevel(MAP_MAX_ZOOM)
            controller.setZoom(8.0)
            controller.setCenter(GeoPoint(lat, lon))
            val marker = Marker(this).apply {
                position = GeoPoint(lat, lon)
                setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
                icon = pinDrawable(context)
                title = cityName
            }
            overlays.add(marker)
        }
    }

    androidx.compose.runtime.LaunchedEffect(timelines) {
        if (selectedLayer !in timelines) {
            selectedLayer = timelines.keys.firstOrNull() ?: WeatherMapLayer.NOWCAST
        }
    }
    androidx.compose.runtime.LaunchedEffect(frames) {
        // По умолчанию — самый свежий кадр, далее время выбирает только пользователь.
        frameIndex = frames.lastIndex.coerceAtLeast(0)
    }
    androidx.compose.runtime.LaunchedEffect(activeFrame) {
        mapView.replaceWeatherOverlay(activeFrame?.let { YandexWeatherOverlay(Graph.http, it) })
    }

    DisposableEffect(mapView) {
        mapView.onResume()
        onDispose {
            mapView.onPause()
            mapView.onDetach()
        }
    }

    Box(Modifier.fillMaxSize()) {
        AndroidView(factory = { mapView }, modifier = Modifier.fillMaxSize())

        Row(
            Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(12.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(Color(0xCC0D0F12))
                .padding(horizontal = 4.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Назад", tint = Color.White)
            }
            Text(cityName, color = Color.White, fontSize = 17.sp, modifier = Modifier.weight(1f))
            Text(
                if (frameLabel == null) "карта…" else "${selectedLayer.title.lowercase()} $frameLabel",
                color = Color.White.copy(alpha = 0.8f),
                fontSize = 13.sp,
                modifier = Modifier.padding(end = 12.dp),
            )
        }

        if (timelines.isNotEmpty()) {
            Column(
                Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(16.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0xD90D0F12))
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(selectedLayer.title, color = Color.White, fontSize = 13.sp, modifier = Modifier.weight(1f))
                    Text(frameLabel ?: "—", color = Color.White.copy(alpha = 0.8f), fontSize = 13.sp)
                }
                if (frames.size > 1) {
                    Slider(
                        value = frameIndex.toFloat(),
                        onValueChange = { value ->
                            frameIndex = value.roundToInt().coerceIn(0, frames.lastIndex)
                        },
                        valueRange = 0f..frames.lastIndex.toFloat(),
                        steps = (frames.size - 2).coerceAtLeast(0),
                    )
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                ) {
                    timelines.keys.forEach { layer ->
                        FilterChip(
                            selected = selectedLayer == layer,
                            onClick = { selectedLayer = layer },
                            label = { Text(layer.title) },
                        )
                        androidx.compose.foundation.layout.Spacer(Modifier.width(6.dp))
                    }
                }
            }
        }
    }
}
