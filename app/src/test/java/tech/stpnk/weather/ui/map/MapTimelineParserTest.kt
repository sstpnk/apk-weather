package tech.stpnk.weather.ui.map

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Assume.assumeTrue
import java.io.File
import tech.stpnk.weather.data.yandex.FlightExtractor

class MapTimelineParserTest {
    @Test
    fun `reads live captured Yandex map page when supplied`() {
        val path = System.getenv("APK_WEATHER_MAP_FIXTURE")
        assumeTrue(!path.isNullOrBlank())
        val result = MapTimelineParser().parse(FlightExtractor.extract(File(path!!).readText()))
        assertEquals(WeatherMapLayer.entries.toSet(), result.keys)
    }
    @Test
    fun `reads every Yandex Weather map timeline from RSC flight`() {
        val result = MapTimelineParser().parse(
            """
            a:{"timelines":{
              "nowcast":[{"baseUrl":"https://api.weather.yandex.ru/frontend/nowcast","time":"100","genTime":"99","suffix":"experiments=x","resolution":[0.02,0.02],"dimensions":[[-25.68,180],[-47.92,71.2]]}],
              "temperature":[{"baseUrl":"https://api.weather.yandex.ru/frontend/raster-maps/temperature","time":"100","genTime":"99","resolution":[0.02,0.02],"dimensions":[[-180,180],[-90,90]]}],
              "wind":[{"baseUrl":"https://api.weather.yandex.ru/frontend/raster-maps/union-wind","time":"100","genTime":"99","resolution":[0.1,0.1],"dimensions":[[-180,180],[-90,90]]}],
              "pressure":[{"baseUrl":"https://api.weather.yandex.ru/frontend/raster-maps/pressure-mm","time":"100","genTime":"99","resolution":[0.1,0.1],"dimensions":[[-180,180],[-90,90]]}],
              "snow":[{"baseUrl":"https://api.weather.yandex.ru/frontend/raster-maps/snow-depth","time":"100","genTime":"99","resolution":[0.1,0.1],"dimensions":[[-180,180],[-90,90]]}]
            }}
            """.trimIndent().replace("\n", ""),
        )

        assertEquals(WeatherMapLayer.entries.toSet(), result.keys)
        assertEquals("https://api.weather.yandex.ru/frontend/raster-maps/union-wind", result.getValue(WeatherMapLayer.WIND).single().baseUrl)
        assertTrue(result.values.all { it.single().generationTime == 99L })
    }
}
