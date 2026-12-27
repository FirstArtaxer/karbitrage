package com.artaxer.coverage

import io.ktor.client.*
import io.ktor.client.engine.mock.*
import io.ktor.client.network.sockets.*
import io.ktor.http.*
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.Instant
import kotlin.test.*

/**
 * Runs fully offline against recorded fixtures, so CI does not depend on exchange availability.
 * The Wallex and Tabdeal fixtures are real captured responses; Nobitex and LBank use the documented
 * shapes (their exact live schemas are confirmed by the VPS smoke check, not here).
 */
class CoverageProbeTest {

    private val now = Instant.fromEpochSeconds(1_700_000_000)
    private val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")

    private fun fixture(name: String): String =
        javaClass.classLoader.getResource("coverage/$name")!!.readText()

    private fun mockClient(): HttpClient = HttpClient(MockEngine { request ->
        when (request.url.encodedPath) {
            "/v1/markets" -> respond(fixture("wallex_markets.json"), HttpStatusCode.OK, jsonHeaders)
            "/v1/depth" -> respond(fixture("wallex_depth.json"), HttpStatusCode.OK, jsonHeaders)
            "/r/api/v1/exchangeInfo" ->
                respond(fixture("tabdeal_exchangeInfo.json"), HttpStatusCode.OK, jsonHeaders)
            "/r/api/v1/depth" ->
                if (request.url.parameters["symbol"] == "BTCIRT")
                    respond(fixture("tabdeal_depth.json"), HttpStatusCode.OK, jsonHeaders)
                else
                    respond("""{"asks":[],"bids":[]}""", HttpStatusCode.OK, jsonHeaders)
            "/v3/markets" -> respond(fixture("nobitex_markets.json"), HttpStatusCode.OK, jsonHeaders)
            "/v3/orderbook/BTC-IRT" ->
                respond(fixture("nobitex_depth.json"), HttpStatusCode.OK, jsonHeaders)
            "/api/v3/market/symbols" ->
                respond(fixture("lbank_symbols.json"), HttpStatusCode.OK, jsonHeaders)
            else -> respond("{}", HttpStatusCode.OK, jsonHeaders)
        }
    })

    private fun entry(
        report: CoverageReport,
        ex: String,
        coin: String,
        quote: QuoteCurrency
    ) = report.entries.single { it.exchange == ex && it.coin.canonical == coin && it.quote == quote }

    @Test
    fun `wallex covers all twelve coins in both quotes`() {
        val report = runBlocking {
            CoverageProbe(listOf(WallexProber(mockClient())), LAUNCH_COINS).run(true, now)
        }
        assertEquals(24, report.entries.size)
        for (c in LAUNCH_COINS) {
            assertTrue(entry(report, "Wallex", c.canonical, QuoteCurrency.TOMAN).book.usable, "missing WALLEX ${c.canonical}/TOMAN")
            assertTrue(entry(report, "Wallex", c.canonical, QuoteCurrency.USDT).book.usable, "missing WALLEX ${c.canonical}/USDT")
        }
        // TON is listed as both TON and GRAM on Wallex; the canonical ticker must be preferred.
        assertEquals("TON", entry(report, "Wallex", "TON", QuoteCurrency.TOMAN).book.nativeBase)
    }

    @Test
    fun `tabdeal resolves TON through the GRAM alias`() {
        val report = runBlocking {
            CoverageProbe(listOf(TabdealProber(mockClient())), LAUNCH_COINS).run(false, now)
        }
        val tonToman = entry(report, "Tabdeal", "TON", QuoteCurrency.TOMAN)
        assertTrue(tonToman.book.usable, "TON/TOMAN not found on Tabdeal")
        assertEquals("GRAM", tonToman.book.nativeBase)
        assertEquals("IRT", tonToman.book.sourceUnit)
        assertEquals("BTC", entry(report, "Tabdeal", "BTC", QuoteCurrency.TOMAN).book.nativeBase)
    }

    @Test
    fun `lbank covers usdt only`() {
        val report = runBlocking {
            CoverageProbe(listOf(LBankProber(mockClient())), LAUNCH_COINS).run(true, now)
        }
        assertEquals(12, report.entries.size)
        for (c in LAUNCH_COINS) {
            assertTrue(entry(report, "LBank", c.canonical, QuoteCurrency.USDT).book.usable, "missing LBANK ${c.canonical}/USDT")
        }
    }

    @Test
    fun `tabdeal depth supplies bid and ask when metadata lacks them`() {
        val report = runBlocking {
            CoverageProbe(listOf(TabdealProber(mockClient())), LAUNCH_COINS).run(true, now)
        }
        val btc = entry(report, "Tabdeal", "BTC", QuoteCurrency.TOMAN).book
        assertNotNull(btc.bestBid)
        assertNotNull(btc.bestAsk)
        assertTrue(btc.bidLevels!! > 0)
    }

    @Test
    fun `a missing market is reported absent, never fabricated`() {
        val coins = LAUNCH_COINS + CoinSpec("XYZ", "Test", listOf("XYZ"))
        val report = runBlocking {
            CoverageProbe(listOf(WallexProber(mockClient())), coins).run(false, now)
        }
        val xyz = entry(report, "Wallex", "XYZ", QuoteCurrency.TOMAN)
        assertFalse(xyz.book.present)
        assertNull(xyz.book.error)
        assertTrue(xyz.book.note!!.contains("no XYZ/TOMAN"))
        assertTrue(report.summary.missing >= 1, "expected at least one missing market")
    }

    @Test
    fun `an unreachable venue is reported as an error for every market`() {
        val client = HttpClient(MockEngine { throw ConnectTimeoutException("timeout") })
        val report = runBlocking {
            CoverageProbe(listOf(WallexProber(client)), LAUNCH_COINS).run(false, now)
        }
        assertEquals(24, report.summary.errors)
        assertTrue(report.entries.all { it.book.error == "connect_timeout" })
    }
}
