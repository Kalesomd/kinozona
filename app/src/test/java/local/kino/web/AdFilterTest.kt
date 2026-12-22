package local.kino.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdFilterTest {

    @Test
    fun onlyConfirmedAdMediaHostIsBlockedByDefault() {
        // Живая проверка 2026-12-16: у «Плеера 4» (kurolesya) пустой VAST оставляет
        // плеер на паузе, а блокировка медиахоста hg.korotinushka.org переводит
        // рекламный ролик в ошибку и запускает основной контент. Остальные
        // медиахосты остаются выключенными до подтверждения безопасного перехода.
        val rules = AdFilter.networkRules()
        assertEquals(listOf("request-ad-video-host-korotinushka"), rules.map { it.id })
        val blocked = AdFilter.shouldBlock("https://hg.korotinushka.org/video/frag.png")
        assertNotNull(blocked)
        assertEquals("request-ad-video-host-korotinushka", blocked!!.id)
        assertFalse(AdFilter.isBlocked("https://xvacdn77.pupibujisareni.com/ad"))
        assertFalse(AdFilter.isBlocked("https://ru7.zona-tv.link/"))
        assertFalse(AdFilter.isBlocked("not a url"))
        assertFalse(AdFilter.isBlocked(null))
    }

    @Test
    fun experimentalRulesMatchOnlyExactHttpsHost() {
        val xva = AdFilter.shouldBlock("https://xvacdn77.pupibujisareni.com/video", includeDisabled = true)
        assertNotNull(xva)
        assertEquals("request-ad-video-host-xvacdn77", xva!!.id)
        assertTrue(AdFilter.isBlocked("https://hg.korotinushka.org/ad", includeDisabled = true))

        assertFalse(AdFilter.isBlocked("http://xvacdn77.pupibujisareni.com/ad", includeDisabled = true))
        assertFalse(AdFilter.isBlocked("https://sub.xvacdn77.pupibujisareni.com/ad", includeDisabled = true))
        assertFalse(AdFilter.isBlocked("https://xvacdn77.pupibujisareni.com.evil.example/ad", includeDisabled = true))
        assertFalse(AdFilter.isBlocked("https://ru7.zona-tv.link/media-router/vv/1.m3u8", includeDisabled = true))
    }

    @Test
    fun rulesHaveEvidenceAndCosmeticRulesStayEnabled() {
        for (rule in AdFilter.rules) {
            assertTrue(rule.id.isNotBlank())
            assertTrue(rule.match.isNotBlank())
            assertTrue(rule.evidence.isNotBlank())
            if (rule.kind != AdRuleKind.REQUEST_HOST) {
                // Единственное выключенное VAST-правило — beloboka: пустой VAST
                // оставляет kurolesya-плеер на паузе, поэтому для P4 блокируется медиахост.
                assertTrue(rule.enabled || rule.id == "vast-empty-beloboka-preroll")
            }
        }
        assertFalse(AdFilter.rules.first { it.id == "vast-empty-beloboka-preroll" }.enabled)
        assertTrue(AdFilter.rules.any { it.kind == AdRuleKind.COSMETIC_TEXT && it.enabled })
        assertEquals(1, AdFilter.rules.count { it.kind == AdRuleKind.REQUEST_HOST && it.enabled })
        assertTrue(AdFilter.rules.any { it.kind == AdRuleKind.REQUEST_HOST && !it.enabled })
        assertTrue(AdFilter.EMPTY_VAST_XML.contains("<VAST"))
    }

    @Test
    fun vastEndpointsGetEmptyVastInsteadOfBlockingError() {
        val ufox = AdFilter.shouldRewriteVast("https://vast.ufouxbwn.com/vast.php?zone=1")
        assertNotNull(ufox)
        assertEquals("vast-empty-ufouxbwn", ufox!!.id)
        assertEquals(AdRuleKind.REQUEST_VAST_EMPTY, ufox.kind)

        val pupi = AdFilter.shouldRewriteVast("https://pupibujisareni.com/do2/abc_DEF-123/vast")
        assertNotNull(pupi)
        assertEquals("vast-empty-pupibujisareni", pupi!!.id)
        assertNotNull(AdFilter.shouldRewriteVast("https://pupibujisareni.com/do2/abc123/vast/?x=1"))

        assertEquals(null, AdFilter.shouldRewriteVast("http://vast.ufouxbwn.com/vast.php"))
        assertEquals(null, AdFilter.shouldRewriteVast("https://vast.ufouxbwn.com/other.php"))
        assertEquals(null, AdFilter.shouldRewriteVast("https://sub.vast.ufouxbwn.com/vast.php"))
        assertEquals(null, AdFilter.shouldRewriteVast("https://pupibujisareni.com/do2/abc/other"))
        assertEquals(null, AdFilter.shouldRewriteVast("https://ru7.zona-tv.link/media-router/vv/1.m3u8"))
        assertEquals(null, AdFilter.shouldRewriteVast("not a url"))
        assertEquals(null, AdFilter.shouldRewriteVast(null))
    }

    @Test
    fun externalPlayerVastEndpointsAreRewrittenToEmptyVast() {
        val vibix = AdFilter.shouldRewriteVast(
            "https://1.vibix.org/vast.php?partner_id=4860095&format=2&cid=1382256,12042730,678294059"
        )
        assertNotNull(vibix)
        assertEquals("vast-empty-vibix", vibix!!.id)
        assertNotNull(AdFilter.shouldRewriteVast("https://1.vibix.org/next?tid=abc&pod=[PODSEQUENCE]"))
        assertEquals(null, AdFilter.shouldRewriteVast("https://2.vibix.org/vast.php?partner_id=4860095"))
        assertEquals(null, AdFilter.shouldRewriteVast("https://1.vibix.org/embed/player"))

        // Beloboka: пустой VAST оставляет kurolesya-плеер на паузе, правило выключено;
        // для P4 блокируется медиахост hg.korotinushka.org (см. выше).
        assertEquals(null, AdFilter.shouldRewriteVast(
            "https://beloboka.link/papk1bctlkst?token=abc&slot=preroll&width=1209&height=420"
        ))
        assertEquals(null, AdFilter.shouldRewriteVast("https://beloboka.link/users-stats/api/v1/sdk.js"))
        assertEquals(null, AdFilter.shouldRewriteVast("https://beloboka.link/q7m4xk9v2n6p?creativeId=204&event=start"))

        val distribrey = AdFilter.shouldRewriteVast(
            "https://distribrey.com/load-xml/?id=386881&roll=pre&dcc=1&maximp=2&imdb=12042730&kp=1382256"
        )
        assertNotNull(distribrey)
        assertEquals("vast-empty-distribrey-loadxml", distribrey!!.id)
        assertNotNull(AdFilter.shouldRewriteVast("https://distribrey.com/load-xml/?id=5241&roll=mid"))
        assertEquals(null, AdFilter.shouldRewriteVast("https://distribrey.com/getads/?id=386881&type=linear"))
        assertEquals(null, AdFilter.shouldRewriteVast("https://distribrey.com/event-init-player/?pid6=386881"))
        assertEquals(null, AdFilter.shouldRewriteVast("https://sub.distribrey.com/load-xml/?id=1"))

        val adstag = AdFilter.shouldRewriteVast(
            "https://r3.adstag0102.xyz/code/video-steam/?id=14&vast=3&channel1=ru7.zona-tv.link"
        )
        assertNotNull(adstag)
        assertEquals("vast-empty-adstag0102", adstag!!.id)
        assertEquals(null, AdFilter.shouldRewriteVast("https://r3.adstag0102.xyz/code/other/?id=14"))
        assertEquals(null, AdFilter.shouldRewriteVast("https://r4.adstag0102.xyz/code/video-steam/?id=14"))
    }

    @Test
    fun playerJsSiteFeedIsRewrittenToEmptyVast() {
        // «Плеер 1» (PlayerJS): wrapper v2.plrjs.org/<site>/<id>.xml ссылается на
        // VASTAdTagURI https://ru7.zona-tv.link/feed?n=cinema&s=p&p=1...; заполненная
        // выдача показывает рекламу 1XBET, а без рекламы сервер сам отдаёт пустой VAST.
        val feed = AdFilter.shouldRewriteVast(
            "https://ru7.zona-tv.link/feed?n=cinema&s=p&p=1&kinopoisk_id=1382256" +
                "&page=https://ru7.zona-tv.link/35945255-proekt-konec-svetaad-01-12.html" +
                "&domain=ru7.zona-tv.link"
        )
        assertNotNull(feed)
        assertEquals("vast-empty-zona-feed", feed!!.id)
        assertEquals(AdRuleKind.REQUEST_VAST_EMPTY, feed.kind)
        assertEquals(
            "vast-empty-zona-feed",
            AdFilter.shouldRewriteVast("https://ru7.zona-tv.link/feed?n=cinema&s=p&p=1&fb")!!.id
        )
        // Служебные и нерекламные пути не затрагиваются.
        assertEquals(null, AdFilter.shouldRewriteVast("https://ru7.zona-tv.link/feedback?n=cinema&s=p"))
        assertEquals(null, AdFilter.shouldRewriteVast("https://ru7.zona-tv.link/feed?n=other&s=p&p=1"))
        assertEquals(null, AdFilter.shouldRewriteVast("https://ru7.zona-tv.link/feed"))
        assertEquals(null, AdFilter.shouldRewriteVast("https://ru7.zona-tv.link/feed/extra?n=cinema"))
        assertEquals(null, AdFilter.shouldRewriteVast("https://evil.example/feed?n=cinema&s=p&p=1"))
        assertEquals(null, AdFilter.shouldRewriteVast("http://ru7.zona-tv.link/feed?n=cinema&s=p&p=1"))
    }
}
