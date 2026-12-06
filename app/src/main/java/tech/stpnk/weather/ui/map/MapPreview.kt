package tech.stpnk.weather.ui.map

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Marker
import tech.stpnk.weather.Graph
import java.time.Instant
import kotlin.math.abs

/**
 * Карточка «Погода на карте»: настоящая карта на тайлах Яндекса + слой осадков,
 * плашка-баннер поверх. Клик открывает полноэкранную карту. Внутри не интерактивна.
 */
@Composable
fun MapPreviewCard(
    cityName: String,
    cityUrl: String,
    lat: Double,
    lon: Double,
    banner: String?,
    onClick: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var timelines by remember(cityUrl, lat, lon) {
        mutableStateOf<Map<WeatherMapLayer, List<YandexMapFrame>>>(emptyMap())
    }
    androidx.compose.runtime.LaunchedEffect(cityUrl, lat, lon, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                val fresh = YandexMapFeed.frames(Graph.http, cityUrl, lat, lon)
                if (fresh.isNotEmpty()) timelines = fresh
                delay(if (fresh.isEmpty()) 15_000L else 5 * 60_000L)
            }
        }
    }

    val mapView = remember(context, cityName, lat, lon) {
        configureOsmdroid(context)
        MapView(context).apply {
            // Compose can detach and reattach the Android view while the card remains alive.
            // Keep its tile provider until DisposableEffect disposes the card itself.
            setDestroyMode(false)
            setTileSource(YandexTileSource())
            zoomController.setVisibility(org.osmdroid.views.CustomZoomButtonsController.Visibility.NEVER)
            setMultiTouchControls(false)
            setMinZoomLevel(MAP_MIN_ZOOM)
            setMaxZoomLevel(MAP_MAX_ZOOM)
            controller.setZoom(7.0)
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

    androidx.compose.runtime.LaunchedEffect(mapView, timelines) {
        mapView.replaceWeatherOverlay(
            timelines[WeatherMapLayer.NOWCAST]?.minByOrNull { abs(it.time - Instant.now().epochSecond) }
                ?.let { YandexWeatherOverlay(Graph.http, it) },
        )
    }
    DisposableEffect(mapView, lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> { mapView.onResume(); mapView.invalidate() }
                Lifecycle.Event.ON_PAUSE -> mapView.onPause()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            mapView.onPause()
            mapView.setDestroyMode(true)
            mapView.onDetach()
        }
    }

    Box(
        Modifier
            .fillMaxWidth()
            .height(190.dp)
            .clip(RoundedCornerShape(16.dp))
    ) {
        AndroidView(factory = { mapView }, modifier = Modifier.fillMaxSize())
        // В предпросмотре жесты не нужны: верхний слой гарантирует открытие
        // полноэкранной карты, а MapView не перехватывает нажатие.
        Box(Modifier.matchParentSize().clickable(onClick = onClick))
        if (banner != null) {
            Row(
                Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(10.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xD9111317))
                    .padding(horizontal = 14.dp, vertical = 11.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(banner, color = Color.White, fontSize = 15.sp, modifier = Modifier.weight(1f))
                Icon(
                    Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}
