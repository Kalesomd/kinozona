package local.kino

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayScaleTest {

    @Test
    fun tvNativeDensityIsNormalizedTo960x540ForChrome() {
        assertEquals(2.0f, DisplayScale.computeUiDensity(1920, 1080, 3.0f, true), 0.001f)
        assertEquals(2.0f, DisplayScale.computeUiDensity(1920, 1080, 2.0f, true), 0.001f)
        assertEquals(4.0f, DisplayScale.computeUiDensity(3840, 2160, 2.0f, true), 0.001f)
        assertEquals(1.3333f, DisplayScale.computeUiDensity(1280, 720, 2.0f, true), 0.001f)
        assertEquals(1.3333f, DisplayScale.computeUiDensity(1280, 720, 1.3333f, true), 0.001f)
        // Слишком маленький экран не уменьшает плотность ниже 1.
        assertEquals(1.0f, DisplayScale.computeUiDensity(800, 454, 1.0f, true), 0.001f)
    }

    @Test
    fun nonTvDevicesKeepSystemDensity() {
        assertEquals(2.625f, DisplayScale.computeUiDensity(2400, 1080, 2.625f, false), 0.001f)
        assertEquals(3.0f, DisplayScale.computeUiDensity(1920, 1080, 3.0f, false), 0.001f)
        assertEquals(2.0f, DisplayScale.computeUiDensity(1080, 2400, 2.0f, false), 0.001f)
    }

    @Test
    fun compactCarNormalizesHighDensityTo800x454Grid() {
        // Автомобильная приставка 800×454 на обычном Android может сообщать
        // плотность 160/240/320/480 dpi: эффективная сетка всегда 800×454 dp.
        assertEquals(1.0f, DisplayScale.computeUiDensity(800, 454, 1.0f, false), 0.001f)
        assertEquals(1.0f, DisplayScale.computeUiDensity(800, 454, 1.5f, false), 0.001f)
        assertEquals(1.0f, DisplayScale.computeUiDensity(800, 454, 2.0f, false), 0.001f)
        assertEquals(1.0f, DisplayScale.computeUiDensity(800, 454, 3.0f, false), 0.001f)
        // Низкую системную плотность не задираем вверх.
        assertEquals(0.75f, DisplayScale.computeUiDensity(800, 454, 0.75f, false), 0.001f)
        assertTrue(DisplayScale.isCompactScreen(800, 454))
        assertTrue(DisplayScale.isCompactScreen(1024, 600))
        // Activity зафиксирована в landscape: если метрики на старте пришли
        // в портретном порядке (454×800), масштаб всё равно нормализуется.
        assertTrue(DisplayScale.isCompactScreen(454, 800))
        assertEquals(1.0f, DisplayScale.computeUiDensity(454, 800, 2.0f, false), 0.001f)
        // 1280×720 при 320 dpi — тоже компактный экран (960×540 dp).
        assertTrue(DisplayScale.isCompactScreen(1280, 720))
        assertEquals(1.3333f, DisplayScale.computeUiDensity(1280, 720, 2.0f, false), 0.001f)
        assertEquals(1.3333f, DisplayScale.computeUiDensity(1280, 720, 1.3333f, false), 0.001f)
        assertFalse(DisplayScale.isCompactScreen(1920, 1080))
        assertEquals(1.5f, DisplayScale.computeUiDensity(1920, 1080, 1.5f, false), 0.001f)
        // 1024×600 при 240 dpi нормализуется к 540 dp по короткой стороне.
        assertEquals(1.1111f, DisplayScale.computeUiDensity(1024, 600, 1.5f, false), 0.001f)
    }

    @Test
    fun tvWebViewportIsAlways1600CssPxWideForFiveColumnGrid() {
        // 1080p: 1920 / 1600 = 1.2 физического px на CSS px → 120%.
        assertEquals(120, DisplayScale.computeWebInitialScalePercent(1920, 1080, true))
        // 720p: 1280 / 1600 = 0.8 → 80%.
        assertEquals(80, DisplayScale.computeWebInitialScalePercent(1280, 720, true))
        // 4K: 3840 / 1600 = 2.4 → 240%.
        assertEquals(240, DisplayScale.computeWebInitialScalePercent(3840, 2160, true))
        // 8K предел ограничения.
        assertEquals(400, DisplayScale.computeWebInitialScalePercent(7680, 4320, true))
        // Низкое ТВ-разрешение не сжимается по системной плотности.
        assertEquals(100, DisplayScale.computeWebInitialScalePercent(800, 454, true))
        // Обычные устройства не масштабируются принудительно.
        assertEquals(0, DisplayScale.computeWebInitialScalePercent(1920, 1080, false))
        assertEquals(0, DisplayScale.computeWebInitialScalePercent(2400, 1080, false))
        assertEquals(0, DisplayScale.computeWebInitialScalePercent(0, 1080, true))
    }

    @Test
    fun compactCarGetsViewportEqualToPhysicalWidthAtAnyDensity() {
        // 800×454: 100% даёт CSS-вьюпорт 800 px независимо от 160–480 dpi.
        assertEquals(100, DisplayScale.computeWebInitialScalePercent(800, 454, false))
        assertEquals(100, DisplayScale.computeWebInitialScalePercent(1024, 600, false))
        assertEquals(100, DisplayScale.computeWebInitialScalePercent(1280, 720, false))
        // Портретный порядок метрик на компактном экране — тот же масштаб.
        assertEquals(100, DisplayScale.computeWebInitialScalePercent(454, 800, false))
    }
}
