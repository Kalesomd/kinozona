package local.kino.web

import java.net.URI
import java.util.Locale

enum class AdRuleKind {
    REQUEST_HOST,
    REQUEST_VAST_EMPTY,
    COSMETIC_SELECTOR,
    COSMETIC_TEXT
}

/**
 * Подтверждённое правило фильтрации.
 * [match] — точечный HTTPS-хост для сетевых запросов или устойчивый признак
 * рекламного элемента для страницы. [evidence] — ссылка на воспроизводимый пример.
 * [enabled] = false означает, что правило задокументировано по наблюдению, но
 * намеренно не применяется по умолчанию до подтверждения безопасного перехода
 * к основному видео (см. research.md, SC-05).
 */
data class AdRule(
    val id: String,
    val kind: AdRuleKind,
    val match: String,
    val evidence: String,
    val enabled: Boolean = true
)

/**
 * Сетевые и косметические правила фильтрации рекламы.
 * Правила добавляются только после воспроизводимого наблюдения.
 */
object AdFilter {
    /** Хост отдельного рекламного видео преролла, наблюдавшийся у фильма и серии. */
    const val AD_VIDEO_HOST = "xvacdn77.pupibujisareni.com"
    /** Второй наблюдаемый хост рекламного видео (живая проверка 2026-12-15). */
    const val AD_VIDEO_HOST_ALT = "hg.korotinushka.org"
    /** Хост VAST-эндпоинта рекламного плагина плеера (живая проверка 2026-12-15). */
    const val VAST_HOST = "vast.ufouxbwn.com"
    const val VAST_PATH = "/vast.php"
    /** VAST-эндпоинт внешнего плеера «Плеер 2» (Kinescope, проверка 2026-12-16). */
    const val VAST_HOST_VIBIX = "1.vibix.org"
    const val VIBIX_VAST_PATH = "/vast.php"
    const val VIBIX_NEXT_PATH = "/next"
    /** VAST-эндпоинт внешнего плеера «Плеер 4» (kurolesya, проверка 2026-12-16). */
    const val VAST_HOST_BELOBOKA = "beloboka.link"
    const val BELOBOKA_VAST_PATH = "/papk1bctlkst"
    /** Верхний VAST-эндпоинт плеера «Плеер 5» (datavex + player-venom: pre/mid/post/nonlinear). */
    const val VAST_HOST_DISTRIBREY = "distribrey.com"
    const val DISTRIBREY_LOAD_XML_PATH = "/load-xml/"
    /** VAST-эндпоинт плеера «Плеер 3» (stravers + rmp-vast). */
    const val VAST_HOST_ADSTAG = "r3.adstag0102.xyz"
    const val ADSTAG_VAST_PATH = "/code/video-steam/"
    /** VAST-фид сайта для «Плеера 1» (PlayerJS): рекламный ролик/баннер 1XBET. */
    const val ZONA_FEED_PATH = "/feed"
    const val ZONA_FEED_MARKER = "n=cinema"
    /** Пустой VAST: валидный ответ «реклама не заполнена», чтобы плеер перешёл к контенту. */
    const val EMPTY_VAST_XML = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><VAST version=\"3.0\"></VAST>"

    val rules: List<AdRule> = listOf(
        AdRule(
            id = "vast-empty-ufouxbwn",
            kind = AdRuleKind.REQUEST_VAST_EMPTY,
            match = "https://$VAST_HOST$VAST_PATH",
            evidence = "research.md: живая проверка 2026-12-15 на эмуляторе — запрос VAST к " +
                "$VAST_HOST$VAST_PATH; ответ 200 с пустым VAST приводит к запуску основного видео " +
                "без преролла у фильма и серии (проверено в приложении)"
        ),
        AdRule(
            id = "vast-empty-pupibujisareni",
            kind = AdRuleKind.REQUEST_VAST_EMPTY,
            match = "https://pupibujisareni.com/do2/{id}/vast",
            evidence = "research.md: живая проверка 2026-12-15 — VAST-запрос плеера к " +
                "pupibujisareni.com/do2/.../vast; тот же VAST-эндпоинт, что и подтверждённый " +
                "$VAST_HOST$VAST_PATH"
        ),
        AdRule(
            id = "vast-empty-vibix",
            kind = AdRuleKind.REQUEST_VAST_EMPTY,
            match = "https://1.vibix.org/vast.php",
            evidence = "research.md: живая проверка 2026-12-16 — «Плеер 2» (Kinescope iframe, " +
                "river-3-329.kinescopecdn.net) запрашивает 1.vibix.org/vast.php; VAST-wrapper " +
                "ведёт на /next и два рекламных embed-ролика kinescope.io (20 с и 15 с) до основного видео"
        ),
        AdRule(
            id = "vast-empty-beloboka-preroll",
            kind = AdRuleKind.REQUEST_VAST_EMPTY,
            match = "https://beloboka.link/papk1bctlkst",
            evidence = "research.md: живая проверка 2026-12-16 — «Плеер 4» (kurolesya iframe) " +
                "запрашивает beloboka.link/papk1bctlkst?slot=preroll; пустой VAST на все 4 " +
                "кандидата оставляет плеер на паузе (no-fill bug), поэтому правило выключено; " +
                "рабочий механизм для P4 — блокировка медиахоста hg.korotinushka.org",
            enabled = false
        ),
        AdRule(
            id = "vast-empty-distribrey-loadxml",
            kind = AdRuleKind.REQUEST_VAST_EMPTY,
            match = "https://distribrey.com/load-xml/",
            evidence = "research.md: живая проверка 2026-12-16 — «Плеер 5» (datavex.ws + " +
                "player-venom) берёт pre/middle/post/nonLinear VAST из distribrey.com/load-xml/; " +
                "ответ VPAID ведёт к cdn.flashtalking.com через цепочку партнёрских VAST"
        ),
        AdRule(
            id = "vast-empty-adstag0102",
            kind = AdRuleKind.REQUEST_VAST_EMPTY,
            match = "https://r3.adstag0102.xyz/code/video-steam/",
            evidence = "research.md: живая проверка 2026-12-16 — «Плеер 3» (aboulia.stravers.live + " +
                "rmp-vast) запрашивает r3.adstag0102.xyz/code/video-steam/?id=14&vast=3; сервер " +
                "сейчас отвечает nobanner, правило фиксирует пустой VAST на случай заполнения"
        ),
        AdRule(
            id = "vast-empty-zona-feed",
            kind = AdRuleKind.REQUEST_VAST_EMPTY,
            match = "https://${NavigationPolicy.TRUSTED_HOST}$ZONA_FEED_PATH",
            evidence = "research.md: живая проверка 2026-12-22 — «Плеер 1» (PlayerJS) получает " +
                "VAST-wrapper с v2.plrjs.org/<site>/<id>.xml, который ссылается на VASTAdTagURI " +
                "https://${NavigationPolicy.TRUSTED_HOST}/feed?n=cinema&s=p&p=N&kinopoisk_id=...; " +
                "заполненная выдача показывает рекламный ролик/баннер 1XBET. Когда рекламы нет, " +
                "сам сервер возвращает пустой VAST 3.0 (65 байт), и плеер запускает основной " +
                "контент, поэтому на запросы /feed?n=cinema... отдаём такой же пустой VAST"
        ),
        AdRule(
            id = "request-ad-video-host-xvacdn77",
            kind = AdRuleKind.REQUEST_HOST,
            match = AD_VIDEO_HOST,
            evidence = "research.md: отдельный рекламный видеоэлемент преролла фильма и серии; " +
                "живая проверка 2026-12-15: блокировка хоста приводит к ошибке рекламного видео " +
                "и остановке перехода к основному ролику — правило выключено до подтверждения пропуска",
            enabled = false
        ),
        AdRule(
            id = "request-ad-video-host-korotinushka",
            kind = AdRuleKind.REQUEST_HOST,
            match = AD_VIDEO_HOST_ALT,
            evidence = "research.md: живая проверка 2026-12-16 — «Плеер 4» (kurolesya iframe) " +
                "получает VAST beloboka.link с MediaFile на hg.korotinushka.org; блокировка " +
                "медиахоста переводит рекламный ролик в ошибку и сразу запускает основной контент " +
                "(P1/P2/P3/P5 защищены пустым VAST и этот хост не запрашивают)",
            enabled = true
        ),
        AdRule(
            id = "cosmetic-ad-containers",
            kind = AdRuleKind.COSMETIC_SELECTOR,
            match = ".ad-banner,.ad-label,.ad-slot,.preroll-overlay,[data-kino-ad],[data-ad],ins.adsbygoogle",
            evidence = "validation/ads.html: статический баннер, подпись, динамический контейнер, " +
                "оверлей преролла; research.md: рекламный оверлей и отсчёт «Реклама 1/2»"
        ),
        AdRule(
            id = "cosmetic-preroll-counter-text",
            kind = AdRuleKind.COSMETIC_TEXT,
            match = "^Реклама\\s+\\d+\\s*/\\s*\\d+$",
            evidence = "research.md: живая проверка 2026-12-15 — подпись «Реклама 1/2» скрыта " +
                "без остановки рекламного видео; SC-05 остаётся открытым, так как само видео не удалено"
        )
    )

    /** Активные по умолчанию сетевые правила. */
    fun networkRules(): List<AdRule> = rules.filter { it.enabled && it.kind == AdRuleKind.REQUEST_HOST }

    /**
     * Возвращает сработавшее правило для HTTPS-запроса или null.
     * [includeDisabled] включает задокументированные экспериментальные правила
     * для отладочных парных проверок.
     */
    fun shouldBlock(url: String?, includeDisabled: Boolean = false): AdRule? {
        if (url.isNullOrBlank()) return null
        val uri = try {
            URI(url.trim())
        } catch (_: Exception) {
            return null
        }
        if (!uri.scheme.equals("https", ignoreCase = true)) return null
        val host = uri.host?.lowercase(Locale.US) ?: return null
        if (uri.userInfo != null) return null
        if (uri.port != -1 && uri.port != 443) return null
        val candidates = if (includeDisabled) rules.filter { it.kind == AdRuleKind.REQUEST_HOST }
        else networkRules()
        for (rule in candidates) {
            if (host == rule.match.lowercase(Locale.US)) return rule
        }
        return null
    }

    fun isBlocked(url: String?, includeDisabled: Boolean = false): Boolean =
        shouldBlock(url, includeDisabled) != null

    /**
     * Возвращает правило пустого VAST-ответа для подтверждённого рекламного
     * эндпоинта плеера. Запрос не блокируется ошибкой, а получает валидный
     * пустой VAST, иначе рекламный плагин повторяет попытки и не запускает видео.
     */
    fun shouldRewriteVast(url: String?): AdRule? {
        if (url.isNullOrBlank()) return null
        val uri = try {
            URI(url.trim())
        } catch (_: Exception) {
            return null
        }
        if (!uri.scheme.equals("https", ignoreCase = true)) return null
        if (uri.userInfo != null) return null
        if (uri.port != -1 && uri.port != 443) return null
        val host = uri.host?.lowercase(Locale.US) ?: return null
        val path = uri.path ?: return null
        if (host == VAST_HOST && path == VAST_PATH) {
            return rules.firstOrNull { it.id == "vast-empty-ufouxbwn" && it.enabled }
        }
        if (host == "pupibujisareni.com" &&
            Regex("^/do2/[A-Za-z0-9_-]+/vast/?$", RegexOption.IGNORE_CASE).matches(path)
        ) {
            return rules.firstOrNull { it.id == "vast-empty-pupibujisareni" && it.enabled }
        }
        if (host == VAST_HOST_VIBIX && (path == VIBIX_VAST_PATH || path == VIBIX_NEXT_PATH)) {
            return rules.firstOrNull { it.id == "vast-empty-vibix" && it.enabled }
        }
        if (host == VAST_HOST_BELOBOKA && path == BELOBOKA_VAST_PATH) {
            return rules.firstOrNull { it.id == "vast-empty-beloboka-preroll" && it.enabled }
        }
        if (host == VAST_HOST_DISTRIBREY &&
            (path == DISTRIBREY_LOAD_XML_PATH || path == DISTRIBREY_LOAD_XML_PATH.trimEnd('/'))
        ) {
            return rules.firstOrNull { it.id == "vast-empty-distribrey-loadxml" && it.enabled }
        }
        if (host == VAST_HOST_ADSTAG && path == ADSTAG_VAST_PATH) {
            return rules.firstOrNull { it.id == "vast-empty-adstag0102" && it.enabled }
        }
        // VAST-фид сайта для PlayerJS («Плеер 1»): только /feed с n=cinema,
        // чтобы не задеть служебные пути вроде /feedback.
        if (host == NavigationPolicy.TRUSTED_HOST &&
            (path == ZONA_FEED_PATH || path == "$ZONA_FEED_PATH/") &&
            (uri.query ?: "").split('&').contains(ZONA_FEED_MARKER)
        ) {
            return rules.firstOrNull { it.id == "vast-empty-zona-feed" && it.enabled }
        }
        return null
    }
}
