package local.kino

import android.content.Context
import android.content.pm.PackageManager
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Адаптивный масштаб интерфейса и WebView.
 *
 * На Android TV / Google TV (и ТВ-приставках с leanback) интерфейс приводится
 * к эталонной сетке 960×540 dp независимо от разрешения и заявленной плотности:
 * 720p → 1.333×, 1080p → 2×, 4K → 4×. Это устраняет «гигантский» интерфейс на
 * приставках, которые при 1080p сообщают плотность 480 dpi (640×360 dp), и
 * сохраняет одинаковую относительную компоновку на разных ТВ.
 *
 * На компактных ландшафтных экранах на обычном Android (автомобильная
 * приставка 800×454 может сообщать плотность 240/320 dpi) плотность
 * ограничивается эталонной сеткой по короткой стороне (не более 540 dp),
 * а WebView получает 1 CSS px на физический px. Иначе интерфейс становится
 * «гигантским», а сайт сжимается до 400–533 CSS px и теряет вёрстку.
 * На обычных телефонах и крупных экранах используется системная плотность.
 */
object DisplayScale {
    private const val UI_REFERENCE_SHORT_SIDE_DP = 540f
    // Виртуальный desktop-вьюпорт для ТВ: при ширине >= 1536 CSS сайт Zona
    // включает сетку 2xl:grid-cols-5 (пять фильмов в ряд), а на 1600×900
    // помещаются шапка, фильтры и полный первый ряд из пяти карточек.
    private const val TV_WEB_TARGET_WIDTH_CSS = 1600f
    private const val TV_MIN_WEB_HEIGHT_PX = 600
    private const val COMPACT_LANDSCAPE_MAX_SHORT_SIDE_PX = 600

    fun isTelevision(context: Context): Boolean {
        val pm = context.packageManager
        return pm.hasSystemFeature(PackageManager.FEATURE_TELEVISION) ||
            pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
    }

    /** Компактный ландшафтный экран обычного Android (авто 800×454 и т. п.). */
    fun isCompactLandscape(screenWidthPx: Int, screenHeightPx: Int): Boolean {
        if (screenWidthPx <= 0 || screenHeightPx <= 0) return false
        val shortSide = min(screenWidthPx, screenHeightPx)
        return screenWidthPx > screenHeightPx &&
            shortSide <= COMPACT_LANDSCAPE_MAX_SHORT_SIDE_PX
    }

    /** Чистая функция для тестов: эффективная плотность в px/dp. */
    fun computeUiDensity(screenWidthPx: Int, screenHeightPx: Int, density: Float, television: Boolean): Float {
        val shortSide = min(screenWidthPx, screenHeightPx).toFloat()
        if (television) {
            val reference = max(1f, shortSide / UI_REFERENCE_SHORT_SIDE_DP)
            return max(1f, reference)
        }
        if (isCompactLandscape(screenWidthPx, screenHeightPx)) {
            val reference = max(1f, shortSide / UI_REFERENCE_SHORT_SIDE_DP)
            return max(1f, min(density, reference))
        }
        return density
    }

    fun uiDensity(context: Context): Float {
        val dm = context.resources.displayMetrics
        return computeUiDensity(
            screenWidthPx = dm.widthPixels,
            screenHeightPx = dm.heightPixels,
            density = dm.density,
            television = isTelevision(context)
        )
    }

    /**
     * Чистая функция: процент initialScale WebView или 0, если масштаб не
     * задаётся. На ТВ масштаб приводит ширину CSS-вьюпорта к 1600 CSS px
     * (100% = 1 CSS px на физический px, как в WebView.setInitialScale).
     * На компактном ландшафтном экране (800×454) — 100%, чтобы вьюпорт был
     * 800×406 CSS px независимо от системной плотности 160/240/320 dpi.
     */
    fun computeWebInitialScalePercent(screenWidthPx: Int, screenHeightPx: Int, television: Boolean): Int {
        if (screenWidthPx <= 0 || screenHeightPx <= 0) return 0
        val longSide = max(screenWidthPx, screenHeightPx)
        val shortSide = min(screenWidthPx, screenHeightPx)
        if (television) {
            if (shortSide < TV_MIN_WEB_HEIGHT_PX) return 100
            return (longSide / TV_WEB_TARGET_WIDTH_CSS * 100f).roundToInt().coerceIn(25, 400)
        }
        return if (isCompactLandscape(screenWidthPx, screenHeightPx)) 100 else 0
    }

    fun webInitialScalePercent(context: Context): Int {
        val dm = context.resources.displayMetrics
        return computeWebInitialScalePercent(
            screenWidthPx = dm.widthPixels,
            screenHeightPx = dm.heightPixels,
            television = isTelevision(context)
        )
    }
}
