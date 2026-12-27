package com.artaxer.coverage

import io.ktor.client.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.datetime.Instant
import kotlinx.serialization.json.*
import java.math.BigDecimal

/**
 * Shared probe logic. A venue's native token -> quote mapping is venue-specific, but once the
 * metadata table is normalised the matching, alias handling and optional depth fetch are common.
 *
 * [fetchDepth] implementations are expected to THROW on transport/parse/HTTP failure (so the
 * failure is classified and surfaced) and to return null only for a legitimately empty book.
 */
abstract class AbstractVenueProber(
    protected val client: HttpClient
) : VenueProber {

    abstract val host: String
    protected val baseUrl: String get() = "https://$host"

    override suspend fun probe(
        table: VenueMarketTable,
        coin: CoinSpec,
        quote: QuoteCurrency,
        now: Instant,
        depth: Boolean
    ): MarketBook {
        table.error?.let {
            return MarketBook(present = false, snapshot = now, error = it)
        }
        val candidates = table.markets.filter { it.quoteCurrency == quote && coin.matches(it.base) }
        if (candidates.isEmpty()) {
            return MarketBook(
                present = false,
                snapshot = now,
                note = "no ${coin.canonical}/$quote market on $exchange"
            )
        }
        // Prefer the exact canonical ticker over an alias (e.g. TON over GRAM) when both exist.
        val ordered = candidates.sortedByDescending { it.base.equals(coin.canonical, ignoreCase = true) }
        val m = ordered.first()
        val distinctBases = ordered.map { it.base }.distinct()
        val note = if (distinctBases.size > 1) {
            "multiple base tokens matched (${distinctBases.joinToString(", ")}); used ${m.base}"
        } else null

        var book = MarketBook(
            present = true,
            nativeSymbol = m.nativeSymbol,
            nativeBase = m.base,
            nativeQuote = m.quoteToken,
            sourceUnit = m.sourceUnit,
            trading = m.trading,
            bidLevels = m.bidLevels,
            askLevels = m.askLevels,
            bestBid = m.bestBid,
            bestAsk = m.bestAsk,
            snapshot = now,
            note = note
        )
        if (depth && !book.hasUsableDepth()) {
            if (supportsDepth) {
                try {
                    val d = fetchDepth(m.nativeSymbol)
                    // Replace both sides together; do not combine partial metadata with a new book.
                    book = book.copy(
                        bestBid = d?.bestBid,
                        bestAsk = d?.bestAsk,
                        bidLevels = d?.bidLevels,
                        askLevels = d?.askLevels
                    )
                } catch (e: Exception) {
                    // A depth failure is reported, not swallowed: an unverified book is not usable.
                    book = book.copy(depthError = classify(e))
                }
            }
            if (book.depthError == null && !book.hasUsableDepth()) {
                book = book.copy(depthError = "invalid_depth")
            }
        }
        return book
    }

    private fun MarketBook.hasUsableDepth(): Boolean =
        (bidLevels ?: 0) > 0 && (askLevels ?: 0) > 0 &&
                bestBid?.toBigDecimalOrNull()?.signum() == 1 &&
                bestAsk?.toBigDecimalOrNull()?.signum() == 1

    protected open suspend fun fetchDepth(nativeSymbol: String): DepthResult? = null

    protected fun bestBid(bids: List<String>): String? = bids.maxByOrNull { BigDecimal(it) }
    protected fun bestAsk(asks: List<String>): String? = asks.minByOrNull { BigDecimal(it) }
}

/** Iranian venue. Local currency is listed as TMN (Toman); USDT markets use USDT. */
class WallexProber(client: HttpClient) : AbstractVenueProber(client) {
    override val exchange = "Wallex"
    override val host = "api.wallex.ir"
    override val supportsDepth = true
    override fun expectedQuotes() = listOf(QuoteCurrency.TOMAN, QuoteCurrency.USDT)

    override suspend fun load(): VenueMarketTable = runCatching {
        val response = client.get("$baseUrl/v1/markets")
        ensureStatus(response)
        val symbols = json(response).get("result")?.jsonObject?.get("symbols")?.jsonObject ?: JsonObject(emptyMap())
        val markets = symbols.mapNotNull { (symbol, value) ->
            val o = value.jsonObject
            val base = o.str("baseAsset") ?: return@mapNotNull null
            val token = o.str("quoteAsset") ?: return@mapNotNull null
            val quote = currencyForToken(token) ?: return@mapNotNull null
            val stats = o.get("stats")?.jsonObject
            NativeMarket(
                nativeSymbol = symbol,
                base = base,
                quoteToken = token,
                quoteCurrency = quote,
                sourceUnit = token,
                bestBid = stats?.str("bidPrice"),
                bestAsk = stats?.str("askPrice"),
                bidLevels = stats?.intField("bidCount"),
                askLevels = stats?.intField("askCount")
            )
        }
        VenueMarketTable(markets = markets)
    }.getOrElse { VenueMarketTable(error = classify(it)) }

    override suspend fun fetchDepth(nativeSymbol: String): DepthResult? {
        val response = client.get("$baseUrl/v1/depth?symbol=$nativeSymbol")
        ensureStatus(response)
        val r = json(response).get("result")?.jsonObject ?: return null
        val bids = r.get("bid")?.jsonArray?.mapNotNull { it.jsonObject.str("price") } ?: emptyList()
        val asks = r.get("ask")?.jsonArray?.mapNotNull { it.jsonObject.str("price") } ?: emptyList()
        return DepthResult(bestBid(bids), bestAsk(asks), bids.size, asks.size)
    }

    private fun currencyForToken(token: String): QuoteCurrency? = when (token.uppercase()) {
        "TMN" -> QuoteCurrency.TOMAN
        "USDT" -> QuoteCurrency.USDT
        else -> null
    }

    private suspend fun json(response: HttpResponse) =
        coverageJson.parseToJsonElement(response.bodyAsText()).jsonObject
}

/** Iranian venue. Local currency is listed as IRT (Rial; 1 TOMAN = 10 IRR); USDT markets use USDT. */
class TabdealProber(client: HttpClient) : AbstractVenueProber(client) {
    override val exchange = "Tabdeal"
    override val host = "api1.tabdeal.org"
    override val supportsDepth = true
    override fun expectedQuotes() = listOf(QuoteCurrency.TOMAN, QuoteCurrency.USDT)

    override suspend fun load(): VenueMarketTable = runCatching {
        val response = client.get("$baseUrl/r/api/v1/exchangeInfo")
        ensureStatus(response)
        val array = coverageJson.parseToJsonElement(response.bodyAsText()).jsonArray ?: JsonArray(emptyList())
        val markets = array.mapNotNull { o ->
            val obj = o.jsonObject
            val base = obj.str("baseAsset") ?: return@mapNotNull null
            val token = obj.str("quoteAsset") ?: return@mapNotNull null
            val quote = currencyForToken(token) ?: return@mapNotNull null
            NativeMarket(
                nativeSymbol = obj.str("symbol") ?: return@mapNotNull null,
                base = base,
                quoteToken = token,
                quoteCurrency = quote,
                sourceUnit = token,
                trading = when (obj.str("status")) {
                    "TRADING" -> true
                    "HALTED" -> false
                    else -> null
                }
            )
        }
        VenueMarketTable(markets = markets)
    }.getOrElse { VenueMarketTable(error = classify(it)) }

    override suspend fun fetchDepth(nativeSymbol: String): DepthResult? {
        val response = client.get("$baseUrl/r/api/v1/depth?symbol=$nativeSymbol")
        ensureStatus(response)
        val o = coverageJson.parseToJsonElement(response.bodyAsText()).jsonObject
        val bids = o.get("bids")?.jsonArray?.mapNotNull { it.jsonArray?.getOrNull(0)?.jsonPrimitive?.content } ?: emptyList()
        val asks = o.get("asks")?.jsonArray?.mapNotNull { it.jsonArray?.getOrNull(0)?.jsonPrimitive?.content } ?: emptyList()
        return DepthResult(bestBid(bids), bestAsk(asks), bids.size, asks.size)
    }

    private fun currencyForToken(token: String): QuoteCurrency? = when (token.uppercase()) {
        "IRT" -> QuoteCurrency.TOMAN
        "USDT" -> QuoteCurrency.USDT
        else -> null
    }
}

/**
 * Iranian venue. Market discovery and depth are served by a single public endpoint
 * `GET /v3/orderbook/all`, which returns every book keyed by its concatenated symbol
 * (e.g. BTCIRT, BTCUSDT). Toncoin is listed as GRAM. No token is required.
 */
class NobitexProber(client: HttpClient) : AbstractVenueProber(client) {
    override val exchange = "Nobitex"
    override val host = "apiv2.nobitex.ir"
    override val supportsDepth = true
    override fun expectedQuotes() = listOf(QuoteCurrency.TOMAN, QuoteCurrency.USDT)

    override suspend fun load(): VenueMarketTable = runCatching {
        val response = client.get("$baseUrl/v3/orderbook/all")
        ensureStatus(response)
        val root = coverageJson.parseToJsonElement(response.bodyAsText()).jsonObject
        if (root.str("status") != "ok") {
            return@runCatching VenueMarketTable(error = "nobitex_status_${root.str("status")}")
        }
        val markets = root.keys.filter { it != "status" }.mapNotNull { symbol ->
            splitSymbol(symbol)?.let { (base, token, quote) ->
                val book = root.getValue(symbol).jsonObject
                val bids = book.get("bids")?.jsonArray?.mapNotNull { it.jsonArray?.getOrNull(0)?.jsonPrimitive?.content } ?: emptyList()
                val asks = book.get("asks")?.jsonArray?.mapNotNull { it.jsonArray?.getOrNull(0)?.jsonPrimitive?.content } ?: emptyList()
                NativeMarket(
                    nativeSymbol = symbol,
                    base = base,
                    quoteToken = token,
                    quoteCurrency = quote,
                    sourceUnit = token,
                    bestBid = bestBid(bids),
                    bestAsk = bestAsk(asks),
                    bidLevels = bids.size,
                    askLevels = asks.size
                )
            }
        }
        VenueMarketTable(markets = markets)
    }.getOrElse { VenueMarketTable(error = classify(it)) }

    override suspend fun fetchDepth(nativeSymbol: String): DepthResult? {
        val response = client.get("$baseUrl/v3/orderbook/$nativeSymbol")
        ensureStatus(response)
        val root = coverageJson.parseToJsonElement(response.bodyAsText()).jsonObject
        val bids = root.get("bids")?.jsonArray?.mapNotNull { it.jsonArray?.getOrNull(0)?.jsonPrimitive?.content } ?: emptyList()
        val asks = root.get("asks")?.jsonArray?.mapNotNull { it.jsonArray?.getOrNull(0)?.jsonPrimitive?.content } ?: emptyList()
        return DepthResult(bestBid(bids), bestAsk(asks), bids.size, asks.size)
    }

    /** Splits a concatenated symbol into (base, quoteToken, quoteCurrency); null for unknown quotes. */
    private fun splitSymbol(symbol: String): Triple<String, String, QuoteCurrency>? {
        for (suffix in listOf("USDT", "IRT")) {
            if (symbol.length > suffix.length && symbol.endsWith(suffix, ignoreCase = true)) {
                val base = symbol.dropLast(suffix.length)
                val quote = if (suffix == "USDT") QuoteCurrency.USDT else QuoteCurrency.TOMAN
                return Triple(base, suffix, quote)
            }
        }
        return null
    }
}

/**
 * Foreign venue, USDT books only. LBank V3 public endpoints require the `ex-timestamp` header in
 * Unix NANOSECONDS (19 digits); the signature is only required for private endpoints. Success is
 * signalled by `code == 200`.
 */
class LBankProber(client: HttpClient) : AbstractVenueProber(client) {
    override val exchange = "LBank"
    override val host = "openapi.lbank.com"
    override val supportsDepth = true
    override fun expectedQuotes() = listOf(QuoteCurrency.USDT)

    override suspend fun load(): VenueMarketTable = runCatching {
        val response = post("/api/v3/market/symbols", buildJsonObject { put("category", "spot") })
        ensureStatus(response)
        val o = coverageJson.parseToJsonElement(response.bodyAsText()).jsonObject
        val code = o.str("code")?.toIntOrNull()
        if (code != 200) {
            return@runCatching VenueMarketTable(error = "lbank_code_${code}: ${o.str("message")}")
        }
        val list = o.get("data")?.jsonObject?.get("list")?.jsonArray ?: JsonArray(emptyList())
        val markets = list.mapNotNull { m ->
            val obj = m.jsonObject
            val base = obj.str("baseCoin") ?: return@mapNotNull null
            val token = obj.str("quoteCoin") ?: return@mapNotNull null
            val quote = currencyForToken(token) ?: return@mapNotNull null
            NativeMarket(
                nativeSymbol = obj.str("symbol") ?: return@mapNotNull null,
                base = base,
                quoteToken = token,
                quoteCurrency = quote,
                sourceUnit = token,
                // Spot state is always 1; listing status must also be online.
                trading = obj.str("status") == "online" && obj.str("state") == "1"
            )
        }
        VenueMarketTable(markets = markets)
    }.getOrElse { VenueMarketTable(error = classify(it)) }

    override suspend fun fetchDepth(nativeSymbol: String): DepthResult? {
        val response = post(
            "/api/v3/market/depth",
            buildJsonObject {
                put("category", "spot")
                put("symbol", nativeSymbol)
            }
        )
        ensureStatus(response)
        val o = coverageJson.parseToJsonElement(response.bodyAsText()).jsonObject
        val code = o.str("code")?.toIntOrNull()
        if (code != 200) throw ApiCodeException(code ?: -1, o.str("message"))
        val data = o.get("data")?.jsonObject ?: return null
        val bids = data.get("bids")?.jsonArray?.mapNotNull { it.jsonObject.str("price") } ?: emptyList()
        val asks = data.get("asks")?.jsonArray?.mapNotNull { it.jsonObject.str("price") } ?: emptyList()
        return DepthResult(bestBid(bids), bestAsk(asks), bids.size, asks.size)
    }

    private suspend fun post(path: String, body: JsonObject): HttpResponse =
        client.post("$baseUrl$path") {
            contentType(ContentType.Application.Json)
            header("ex-timestamp", System.currentTimeMillis() * 1_000_000L)
            setBody(coverageJson.encodeToString(JsonObject.serializer(), body))
        }

    private fun currencyForToken(token: String): QuoteCurrency? = when (token.uppercase()) {
        "USDT" -> QuoteCurrency.USDT
        else -> null
    }
}
