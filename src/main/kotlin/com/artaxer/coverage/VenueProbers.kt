package com.artaxer.coverage

import io.ktor.client.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.datetime.Instant
import kotlinx.serialization.json.*
import java.math.BigDecimal
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Shared probe logic. A venue's native token -> quote mapping is venue-specific, but once the
 * metadata table is normalised the matching, alias handling and optional depth fetch are common.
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
        if (depth && supportsDepth && book.bestBid == null && book.bestAsk == null) {
            fetchDepth(m.nativeSymbol)?.let { d ->
                book = book.copy(
                    bestBid = book.bestBid ?: d.bestBid,
                    bestAsk = book.bestAsk ?: d.bestAsk,
                    bidLevels = book.bidLevels ?: d.bidLevels,
                    askLevels = book.askLevels ?: d.askLevels
                )
            }
        }
        return book
    }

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

    override suspend fun fetchDepth(nativeSymbol: String): DepthResult? = runCatching {
        val response = client.get("$baseUrl/v1/depth?symbol=$nativeSymbol")
        ensureStatus(response)
        val r = json(response).get("result")?.jsonObject ?: return@runCatching null
        val bids = r.get("bid")?.jsonArray?.mapNotNull { it.jsonObject.str("price") } ?: emptyList()
        val asks = r.get("ask")?.jsonArray?.mapNotNull { it.jsonObject.str("price") } ?: emptyList()
        DepthResult(bestBid(bids), bestAsk(asks), bids.size, asks.size)
    }.getOrElse { null }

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

    override suspend fun fetchDepth(nativeSymbol: String): DepthResult? = runCatching {
        val response = client.get("$baseUrl/r/api/v1/depth?symbol=$nativeSymbol")
        ensureStatus(response)
        val o = coverageJson.parseToJsonElement(response.bodyAsText()).jsonObject
        val bids = o.get("bids")?.jsonArray?.mapNotNull { it.jsonArray?.getOrNull(0)?.jsonPrimitive?.content } ?: emptyList()
        val asks = o.get("asks")?.jsonArray?.mapNotNull { it.jsonArray?.getOrNull(0)?.jsonPrimitive?.content } ?: emptyList()
        DepthResult(bestBid(bids), bestAsk(asks), bids.size, asks.size)
    }.getOrElse { null }

    private fun currencyForToken(token: String): QuoteCurrency? = when (token.uppercase()) {
        "IRT" -> QuoteCurrency.TOMAN
        "USDT" -> QuoteCurrency.USDT
        else -> null
    }
}

/** Iranian venue. Local currency is listed as IRT (Rial); USDT markets use USDT. */
class NobitexProber(client: HttpClient) : AbstractVenueProber(client) {
    override val exchange = "Nobitex"
    override val host = "api.nobitex.ir"
    override val supportsDepth = true
    override fun expectedQuotes() = listOf(QuoteCurrency.TOMAN, QuoteCurrency.USDT)

    override suspend fun load(): VenueMarketTable = runCatching {
        val response = client.get("$baseUrl/v3/markets")
        ensureStatus(response)
        val root = coverageJson.parseToJsonElement(response.bodyAsText())
        val array = when (root) {
            is JsonArray -> root
            is JsonObject -> root.get("data")?.jsonArray ?: JsonArray(emptyList())
            else -> JsonArray(emptyList())
        }
        val markets = array.mapNotNull { m ->
            val obj = m.jsonObject
            val id = obj.str("id") ?: return@mapNotNull null
            val base = obj.str("base_currency") ?: return@mapNotNull null
            val token = obj.str("quote_currency") ?: return@mapNotNull null
            val quote = currencyForToken(token) ?: return@mapNotNull null
            NativeMarket(
                nativeSymbol = id,
                base = base,
                quoteToken = token,
                quoteCurrency = quote,
                sourceUnit = token,
                trading = obj.boolField("enabled")
            )
        }
        VenueMarketTable(markets = markets)
    }.getOrElse { VenueMarketTable(error = classify(it)) }

    override suspend fun fetchDepth(nativeSymbol: String): DepthResult? = runCatching {
        val response = client.get("$baseUrl/v3/orderbook/$nativeSymbol")
        ensureStatus(response)
        val data = coverageJson.parseToJsonElement(response.bodyAsText()).jsonObject
            .get("data")?.jsonObject ?: return@runCatching null
        val bids = data.get("buys")?.jsonArray?.mapNotNull { it.jsonArray?.getOrNull(0)?.jsonPrimitive?.content } ?: emptyList()
        val asks = data.get("sells")?.jsonArray?.mapNotNull { it.jsonArray?.getOrNull(0)?.jsonPrimitive?.content } ?: emptyList()
        DepthResult(bestBid(bids), bestAsk(asks), bids.size, asks.size)
    }.getOrElse { null }

    private fun currencyForToken(token: String): QuoteCurrency? = when (token.uppercase()) {
        "IRT" -> QuoteCurrency.TOMAN
        "USDT" -> QuoteCurrency.USDT
        else -> null
    }
}

/**
 * Foreign venue. USDT books only. LBank V3 wraps every request in an envelope and may require an
 * API key pair to compute the signature even for public data; provide L_BANK_API_KEY /
 * L_BANK_SECRET to enable a signed request.
 */
class LBankProber(
    client: HttpClient,
    private val apiKey: String? = null,
    private val secretKey: String? = null
) : AbstractVenueProber(client) {
    override val exchange = "LBank"
    override val host = "openapi.lbank.com"
    override val supportsDepth = true
    override fun expectedQuotes() = listOf(QuoteCurrency.USDT)

    override suspend fun load(): VenueMarketTable = runCatching {
        val response = post("/api/v3/market/symbols", buildJsonObject { })
        ensureStatus(response)
        val o = coverageJson.parseToJsonElement(response.bodyAsText()).jsonObject
        val code = o.str("code")?.toIntOrNull()
        if (code != 0) {
            return@runCatching VenueMarketTable(
                error = "lbank_code_${code}: ${o.str("message") ?: "unknown"}"
            )
        }
        val data = o.get("data") ?: return@runCatching VenueMarketTable(error = "lbank_no_data")
        val array = when (data) {
            is JsonArray -> data
            is JsonObject -> data.get("symbols")?.jsonArray ?: JsonArray(emptyList())
            else -> JsonArray(emptyList())
        }
        val markets = array.mapNotNull { m ->
            val obj = m.jsonObject
            val symbol = obj.str("symbol") ?: return@mapNotNull null
            val base = obj.str("baseCcy") ?: return@mapNotNull null
            val token = obj.str("quoteCcy") ?: return@mapNotNull null
            val quote = currencyForToken(token) ?: return@mapNotNull null
            NativeMarket(
                nativeSymbol = symbol,
                base = base,
                quoteToken = token,
                quoteCurrency = quote,
                sourceUnit = token,
                trading = when (obj.str("state")) {
                    "NORMAL" -> true
                    "HALTED" -> false
                    else -> null
                }
            )
        }
        VenueMarketTable(markets = markets)
    }.getOrElse { VenueMarketTable(error = classify(it)) }

    override suspend fun fetchDepth(nativeSymbol: String): DepthResult? = runCatching {
        val response = post(
            "/api/v3/market/depth",
            buildJsonObject { put("symbol", nativeSymbol) }
        )
        ensureStatus(response)
        val o = coverageJson.parseToJsonElement(response.bodyAsText()).jsonObject
        if (o.str("code")?.toIntOrNull() != 0) return@runCatching null
        val depth = o.get("data")?.jsonObject?.get("depth")?.jsonObject ?: return@runCatching null
        val bids = depth.get("bids")?.jsonArray?.mapNotNull { it.jsonArray?.getOrNull(0)?.jsonPrimitive?.content } ?: emptyList()
        val asks = depth.get("asks")?.jsonArray?.mapNotNull { it.jsonArray?.getOrNull(0)?.jsonPrimitive?.content } ?: emptyList()
        DepthResult(bestBid(bids), bestAsk(asks), bids.size, asks.size)
    }.getOrElse { null }

    private suspend fun post(path: String, data: JsonObject): HttpResponse = client.post("$baseUrl$path") {
        contentType(ContentType.Application.Json)
        setBody(envelope(data))
    }

    private fun envelope(data: JsonObject): String {
        val body = buildJsonObject {
            put("category", "spot")
            put("data", data)
            put("version", "3")
            put("timestamp", System.currentTimeMillis())
        }
        val signed = if (secretKey != null) {
            JsonObject(body.toMap() + ("sign" to JsonPrimitive(sign(body, secretKey!!))))
        } else body
        return coverageJson.encodeToString(JsonObject.serializer(), signed)
    }

    private fun currencyForToken(token: String): QuoteCurrency? = when (token.uppercase()) {
        "USDT" -> QuoteCurrency.USDT
        else -> null
    }

    /** Best-effort LBank V3 signature: HMAC-SHA512 over the canonical body, hex, lower-case. */
    private fun sign(body: JsonObject, secret: String): String {
        val canonical = body.keys.sorted().joinToString("&") { key -> "$key=${body[key]}" }
        val mac = Mac.getInstance("HmacSHA512")
        mac.init(SecretKeySpec(secret.toByteArray(), "HmacSHA512"))
        return mac.doFinal(canonical.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}
