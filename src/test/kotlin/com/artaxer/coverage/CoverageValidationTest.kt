package com.artaxer.coverage

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.Instant
import kotlin.test.*

class CoverageValidationTest {
    private val now = Instant.parse("2026-12-27T00:00:00Z")
    private val btc = CoinSpec("BTC", "Bitcoin", listOf("BTC"))
    private val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")

    private fun tabdealReport(depth: String): CoverageReport {
        val client = HttpClient(MockEngine { request ->
            when (request.url.encodedPath) {
                "/r/api/v1/exchangeInfo" -> respond(
                    """[
                        {"symbol":"BTCIRT","baseAsset":"BTC","quoteAsset":"IRT","status":"TRADING"},
                        {"symbol":"BTCUSDT","baseAsset":"BTC","quoteAsset":"USDT","status":"TRADING"}
                    ]""",
                    HttpStatusCode.OK, jsonHeaders
                )
                "/r/api/v1/depth" -> respond(depth, HttpStatusCode.OK, jsonHeaders)
                else -> error("Unexpected request: ${request.url}")
            }
        })
        return try {
            runBlocking { CoverageProbe(listOf(TabdealProber(client)), listOf(btc)).run(true, now) }
        } finally {
            client.close()
        }
    }

    private fun assertDepthGaps(report: CoverageReport) {
        assertEquals(2, report.summary.depthFailures)
        assertEquals(0, report.summary.present)
        assertEquals(0, report.summary.missing)
        assertEquals(2, report.summary.gaps.size)
        assertTrue(report.entries.all { it.book.present && !it.book.usable && it.book.depthError != null })
    }

    @Test
    fun `empty books create depth gaps instead of passing coverage`() {
        assertDepthGaps(tabdealReport("""{"bids":[],"asks":[]}"""))
    }

    @Test
    fun `bid-only and ask-only depth books create coverage gaps`() {
        for (depth in listOf(
            """{"bids":[["100","1"]],"asks":[]}""",
            """{"bids":[],"asks":[["101","1"]]}"""
        )) {
            assertDepthGaps(tabdealReport(depth))
        }
    }

    @Test
    fun `nonpositive depth prices cannot pass coverage`() {
        for (price in listOf("0", "-1")) {
            assertDepthGaps(tabdealReport("""{"bids":[["$price","1"]],"asks":[["101","1"]]}"""))
        }
    }

    private fun partialMarket(bidOnly: Boolean) = VenueMarketTable(markets = listOf(
        NativeMarket(
            "BTCTMN", "BTC", "TMN", QuoteCurrency.TOMAN, "TMN",
            bestBid = if (bidOnly) "90" else null,
            bestAsk = if (bidOnly) null else "110",
            bidLevels = if (bidOnly) 1 else 0,
            askLevels = if (bidOnly) 0 else 1
        )
    ))

    @Test
    fun `one-sided metadata is replaced by a complete fetched book`() {
        for (bidOnly in listOf(true, false)) {
            var requests = 0
            val client = HttpClient(MockEngine { request ->
                assertEquals("/v1/depth", request.url.encodedPath)
                requests++
                respond(
                    """{"result":{"bid":[{"price":"100","quantity":"1"}],"ask":[{"price":"101","quantity":"1"}]}}""",
                    HttpStatusCode.OK, jsonHeaders
                )
            })
            try {
                val book = runBlocking {
                    WallexProber(client).probe(partialMarket(bidOnly), btc, QuoteCurrency.TOMAN, now, true)
                }
                assertEquals(1, requests)
                assertTrue(book.usable)
                assertEquals("100", book.bestBid)
                assertEquals("101", book.bestAsk)
                assertEquals(1, book.bidLevels)
                assertEquals(1, book.askLevels)
                assertNull(book.depthError)
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun `one-sided metadata cannot hide a failed depth request`() {
        val client = HttpClient(MockEngine { respond("{}", HttpStatusCode.ServiceUnavailable, jsonHeaders) })
        try {
            for (bidOnly in listOf(true, false)) {
                val book = runBlocking {
                    WallexProber(client).probe(partialMarket(bidOnly), btc, QuoteCurrency.TOMAN, now, true)
                }
                assertFalse(book.usable)
                assertEquals("http_503", book.depthError)
            }
        } finally {
            client.close()
        }
    }

    @Test
    fun `metadata-only probes do not require a two-sided book`() {
        val client = HttpClient(MockEngine { error("Metadata-only probe must not request depth") })
        try {
            val book = runBlocking {
                WallexProber(client).probe(partialMarket(true), btc, QuoteCurrency.TOMAN, now, false)
            }
            assertTrue(book.usable)
            assertNull(book.depthError)
        } finally {
            client.close()
        }
    }

    private fun lbankReport(status: String, state: Int): CoverageReport {
        val client = HttpClient(MockEngine { request ->
            val response = when (request.url.encodedPath) {
                "/api/v3/market/symbols" ->
                    """{"code":200,"data":{"list":[{"symbol":"btc_usdt","baseCoin":"BTC","quoteCoin":"USDT","status":"$status","state":$state}]}}"""
                "/api/v3/market/depth" ->
                    """{"code":200,"data":{"bids":[{"price":"100","quantity":"1"}],"asks":[{"price":"101","quantity":"1"}]}}"""
                else -> error("Unexpected request: ${request.url}")
            }
            respond(response, HttpStatusCode.OK, jsonHeaders)
        })
        return try {
            runBlocking { CoverageProbe(listOf(LBankProber(client)), listOf(btc)).run(true, now) }
        } finally {
            client.close()
        }
    }

    @Test
    fun `LBank offline markets fail coverage even when state is one`() {
        val report = lbankReport("offline", 1)
        val book = report.entries.single().book
        assertTrue(book.present)
        assertEquals(false, book.trading)
        assertFalse(book.usable)
        assertEquals(1, report.summary.halted)
        assertEquals(0, report.summary.present)
        assertTrue(report.summary.gaps.single().contains("halted"))
    }

    @Test
    fun `LBank online markets still respect the trading state`() {
        assertTrue(lbankReport("online", 1).summary.gaps.isEmpty())
        val halted = lbankReport("online", 0)
        assertEquals(1, halted.summary.halted)
        assertFalse(halted.entries.single().book.usable)
    }
}
