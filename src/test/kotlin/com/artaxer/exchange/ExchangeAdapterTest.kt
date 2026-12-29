package com.artaxer.exchange

import com.artaxer.market.*
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.client.request.HttpRequestData
import io.ktor.http.*
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlinx.serialization.json.*
import java.util.UUID
import kotlin.test.*

class ExchangeAdapterTest {
    private val now = Instant.parse("2026-12-29T12:00:00Z")
    private val clock = object : Clock { override fun now() = now }
    private fun fixture(name: String): String {
        val text = javaClass.getResource("/coverage/$name.json")!!.readText()
        // Day-1 Wallex metadata retained only result. Restore its documented envelope in
        // this fixture helper, keeping production validation strict.
        return if (name == "wallex_markets") JsonObject(
            Json.parseToJsonElement(text).jsonObject + ("success" to JsonPrimitive(true))).toString() else text
    }
    private fun client(body: String, inspect: (HttpRequestData) -> Unit = {}) = HttpClient(MockEngine { request ->
        inspect(request)
        respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
    })
    private fun definition(venue: Exchange, base: Asset = Asset.BTC, quote: Currency = Currency.USDT,
                           symbol: String = "BTCUSDT", unit: PriceUnit = PriceUnit.USDT) = MarketDefinition(
        UUID.randomUUID(), UUID.randomUUID(), venue, base, quote, symbol, unit,
        MarketRules(Decimal.parse("0.00000001"), Decimal.parse("0.01"), Decimal.parse("0"), Decimal.parse("0"), Decimal.parse("0.001")))
    private fun metadata(m: MarketDefinition, trading: Boolean? = true) = ExchangeMarket(m.nativeSymbol, m.base.name,
        if (m.quote == Currency.USDT) "USDT" else if (m.exchange == Exchange.WALLEX) "TMN" else "IRT", trading, buildJsonObject {})
    private fun depth(venue: Exchange, bids: String = "[[\"100\",\"0.123456789012345678\"]]",
                      asks: String = "[[\"101\",\"2\"]]", symbol: String = "BTCUSDT"): String {
        fun objects(text: String) = Json.parseToJsonElement(text).jsonArray.joinToString(",", "[", "]") {
            val p = it.jsonArray; "{\"price\":${p[0]},\"quantity\":${p[1]}}"
        }
        return when (venue) {
            Exchange.NOBITEX -> """{"status":"ok","lastUpdate":1798545600000,"bids":$bids,"asks":$asks}"""
            Exchange.TABDEAL -> """{"bids":$bids,"asks":$asks}"""
            Exchange.WALLEX -> """{"success":true,"result":{"bid":${objects(bids)},"ask":${objects(asks)}}}"""
            Exchange.LBANK -> """{"code":200,"data":{"symbol":"$symbol","snapshotTime":"1798545600000","bids":${objects(bids)},"asks":${objects(asks)}}}"""
        }
    }

    @Test fun `all 87 required books map exactly and normalize both price units`() = runBlocking<Unit> {
        assertEquals(87, LaunchMarkets.required.size)
        assertEquals(87, LaunchMarkets.required.distinct().size)
        for (required in LaunchMarkets.required) {
            val unit = if (required.quote == Currency.USDT) PriceUnit.USDT else if (required.exchange == Exchange.WALLEX) PriceUnit.TOMAN else PriceUnit.IRR
            val token = if (required.quote == Currency.USDT) "USDT" else if (required.exchange == Exchange.WALLEX) "TMN" else "IRT"
            val symbol = if (required.exchange == Exchange.LBANK) "${required.base.name.lowercase()}_usdt" else required.base.name + token
            val m = definition(required.exchange, required.base, required.quote, symbol, unit)
            client(depth(required.exchange, symbol = symbol)) { request ->
                assertFalse(request.url.toString().contains("fapi"))
                if (required.exchange == Exchange.LBANK) {
                    assertEquals(HttpMethod.Post, request.method)
                    val body = Json.parseToJsonElement((request.body as io.ktor.http.content.TextContent).text).jsonObject
                    assertEquals("spot", body["category"]!!.jsonPrimitive.content)
                    assertEquals("200", body["depth"]!!.jsonPrimitive.content)
                    assertEquals(symbol, body["symbol"]!!.jsonPrimitive.content)
                } else if (required.exchange != Exchange.NOBITEX) assertEquals(symbol, request.url.parameters["symbol"])
            }.use { client ->
                val adapter = ExchangeAdapters.create(required.exchange, client, clock)
                val book = adapter.snapshot(m, metadata(m))
                assertEquals(if (unit == PriceUnit.IRR) "10" else "100", book.bids.first().price.toString())
                assertEquals("0.123456789012345678", book.bids.first().quantity.toString())
                assertEquals(m.id, book.marketId)
                assertEquals(now, book.receivedAt)
                assertEquals(required.exchange in listOf(Exchange.NOBITEX, Exchange.LBANK), book.exchangeTime != null)
                assertEquals(book.sourceReference, adapter.snapshot(m, metadata(m)).sourceReference)
            }
        }
    }

    @Test fun `real captured metadata preserves native identifiers and filters`() = runBlocking<Unit> {
        val names = mapOf(Exchange.NOBITEX to "nobitex_orderbook_all", Exchange.WALLEX to "wallex_markets",
            Exchange.TABDEAL to "tabdeal_exchangeInfo", Exchange.LBANK to "lbank_symbols")
        for ((venue, name) in names) client(fixture(name)).use { c ->
            val markets = ExchangeAdapters.create(venue, c, clock).markets()
            assertTrue(markets.isNotEmpty())
            assertTrue(markets.all { it.nativeSymbol.isNotBlank() && it.baseToken.isNotBlank() && it.raw.isNotEmpty() })
            if (venue == Exchange.LBANK) assertTrue(markets.all { it.quoteToken == "USDT" })
        }
    }

    @Test fun `captured full depth fixtures parse without Double conversions`() = runBlocking<Unit> {
        for ((venue, name) in mapOf(Exchange.WALLEX to "wallex_depth", Exchange.TABDEAL to "tabdeal_depth")) {
            val m = definition(venue, quote = Currency.TOMAN, symbol = if (venue == Exchange.WALLEX) "BTCTMN" else "BTCIRT", unit = PriceUnit.IRR)
            client(fixture(name)).use { c ->
                val book = ExchangeAdapters.create(venue, c, clock).snapshot(m, metadata(m))
                assertTrue(book.bids.size > 1 && book.asks.size > 1)
            }
        }
        val m = definition(Exchange.LBANK)
        client(fixture("lbank_depth")).use { c ->
            assertEquals("49949.9", ExchangeAdapters.create(m.exchange, c, clock).snapshot(m, metadata(m)).bids.first().price.toString())
        }
    }

    @Test fun `invalid books fail for every venue without manufacturing levels`() = runBlocking<Unit> {
        val invalidSides = listOf("[]", "[[\"NaN\",\"1\"]]", "[[\"0\",\"1\"]]", "[[\"100\",\"-1\"]]",
            "[[\"100\",\"1\"],[\"100\",\"2\"]]", "[[\"99\",\"1\"],[\"100\",\"2\"]]", "[[\"102\",\"1\"]]",
            "[[\"100\",\"0.0000000000000000001\"]]")
        for (venue in Exchange.entries) for (bids in invalidSides) client(depth(venue, bids)).use { c ->
            val m = definition(venue)
            assertFailsWith<Exception>("$venue $bids") { ExchangeAdapters.create(venue, c, clock).snapshot(m, metadata(m)) }
        }
    }

    @Test fun `missing data error envelopes and HTTP failures are visible`() = runBlocking<Unit> {
        for (venue in Exchange.entries) for (body in listOf("{}", "null", "{\"code\":400,\"error\":\"bad\"}")) client(body).use { c ->
            val m = definition(venue)
            assertFailsWith<Exception> { ExchangeAdapters.create(venue, c, clock).snapshot(m, metadata(m)) }
            assertFailsWith<Exception> { ExchangeAdapters.create(venue, c, clock).markets() }
        }
        HttpClient(MockEngine { respond("busy", HttpStatusCode.TooManyRequests) }).use { c ->
            val m = definition(Exchange.LBANK)
            assertFailsWith<ExchangeDataException> { ExchangeAdapters.create(m.exchange, c).snapshot(m, metadata(m)) }
        }
    }

    @Test fun `paused markets identity mismatches and uncertified aliases fail before traffic`() = runBlocking<Unit> {
        for (venue in Exchange.entries) client(depth(venue)) { fail("Invalid identity generated traffic") }.use { c ->
            val adapter = ExchangeAdapters.create(venue, c, clock)
            val m = definition(venue)
            for (bad in listOf(metadata(m, false), metadata(m).copy(baseToken = "BTC2"), metadata(m).copy(quoteToken = "USD"), metadata(m).copy(nativeSymbol = "ETHUSDT"))) {
                assertFailsWith<ExchangeDataException> { adapter.snapshot(m, bad) }
            }
            val ton = definition(venue, base = Asset.TON)
            assertFailsWith<ExchangeDataException> { adapter.snapshot(ton, metadata(ton).copy(baseToken = "GRAM")) }
        }
        client(depth(Exchange.NOBITEX)).use { c ->
            val m = definition(Exchange.NOBITEX, base = Asset.TON, symbol = "GRAMUSDT")
            ExchangeAdapters.create(m.exchange, c, clock, mapOf("GRAM" to Asset.TON)).snapshot(m, metadata(m).copy(baseToken = "GRAM"))
        }
    }

    @Test fun `LBank spot product and returned symbol are checked`() = runBlocking<Unit> {
        client(fixture("lbank_symbols").replace("\"spot\"", "\"linear\"")).use { c ->
            assertFailsWith<ExchangeDataException> { ExchangeAdapters.create(Exchange.LBANK, c).markets() }
        }
        client(depth(Exchange.LBANK, symbol = "ETHUSDT")).use { c ->
            val m = definition(Exchange.LBANK)
            assertFailsWith<ExchangeDataException> { ExchangeAdapters.create(m.exchange, c).snapshot(m, metadata(m)) }
        }
    }

    @Test fun `missing quantity and malformed timestamps are rejected`() = runBlocking<Unit> {
        for (venue in Exchange.entries) {
            val good = depth(venue)
            val missingQuantity = if (venue == Exchange.WALLEX || venue == Exchange.LBANK)
                good.replace(",\"quantity\":\"0.123456789012345678\"", "")
            else good.replace(",\"0.123456789012345678\"", "")
            client(missingQuantity).use { c ->
                val m = definition(venue)
                assertFailsWith<Exception> { ExchangeAdapters.create(venue, c, clock).snapshot(m, metadata(m)) }
            }
        }
        for (venue in listOf(Exchange.NOBITEX, Exchange.LBANK)) client(depth(venue).replace("1798545600000", "invalid")).use { c ->
            val m = definition(venue)
            assertFailsWith<Exception> { ExchangeAdapters.create(venue, c, clock).snapshot(m, metadata(m)) }
        }
    }

    @Test fun `captured metadata maps all 84 coin books with explicitly certified TON aliases`() = runBlocking<Unit> {
        val names = mapOf(Exchange.NOBITEX to "nobitex_orderbook_all", Exchange.WALLEX to "wallex_markets",
            Exchange.TABDEAL to "tabdeal_exchangeInfo", Exchange.LBANK to "lbank_symbols")
        for ((venue, name) in names) client(fixture(name)).use { c ->
            val markets = ExchangeAdapters.create(venue, c, clock).markets()
            for (required in LaunchMarkets.required.filter { it.exchange == venue && it.base != Asset.USDT }) {
                val base = if (required.base == Asset.TON && venue != Exchange.WALLEX) "GRAM" else required.base.name
                val quote = if (required.quote == Currency.USDT) "USDT" else if (venue == Exchange.WALLEX) "TMN" else "IRT"
                assertEquals(1, markets.count { it.baseToken == base && it.quoteToken == quote }, "$required")
            }
        }
    }

    @Test fun `only four approved exchanges are selectable`() {
        assertEquals(setOf("NOBITEX", "WALLEX", "TABDEAL", "LBANK"), ExchangeAdapters.enabled.map { it.name }.toSet())
        for (name in listOf("Coinex", "Bitpin", "Binance", "unknown")) assertFailsWith<IllegalArgumentException> { ExchangeAdapters.parse(name) }
    }
}
