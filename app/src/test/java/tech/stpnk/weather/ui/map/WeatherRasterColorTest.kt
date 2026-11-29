package tech.stpnk.weather.ui.map

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class WeatherRasterColorTest {
    @Test
    fun `empty pixels are transparent for every layer`() {
        WeatherMapLayer.entries.forEach { layer ->
            assertEquals(0, WeatherRasterColor.color(layer, 0x00ffffff))
        }
    }

    @Test
    fun `encoded values are mapped through each layer palette`() {
        val encoded = 0x80000000.toInt()
        val colors = listOf(WeatherMapLayer.TEMPERATURE, WeatherMapLayer.WIND, WeatherMapLayer.PRESSURE, WeatherMapLayer.SNOW)
            .map { WeatherRasterColor.color(it, encoded) }
        assertEquals(4, colors.distinct().size)
        colors.forEach { assertEquals(0xb0, it ushr 24) }
    }

    @Test
    fun `precipitation strength changes the rendered color`() {
        assertEquals(0, WeatherRasterColor.color(WeatherMapLayer.NOWCAST, 0x08ff0000))
        assertNotEquals(0, WeatherRasterColor.color(WeatherMapLayer.NOWCAST, 0x80ff0000.toInt()))
        assertNotEquals(
            WeatherRasterColor.color(WeatherMapLayer.NOWCAST, 0x80ff0000.toInt()),
            WeatherRasterColor.color(WeatherMapLayer.NOWCAST, 0xffff0000.toInt()),
        )
    }
}
