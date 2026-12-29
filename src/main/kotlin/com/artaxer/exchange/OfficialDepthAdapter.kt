package com.artaxer.exchange

import com.artaxer.market.*
import io.ktor.client.HttpClient
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlinx.serialization.json.*
import java.security.MessageDigest
import java.util.UUID

/** REST snapshot contracts. Transport lifecycle belongs to the caller. Ticker aliases require
 * explicit per-venue asset certification; no substring matching or implicit GRAM substitution.
 */
class OfficialDepthAdapter internal constructor(
    override val exchange: Exchange,
    private val client: HttpClient,
    private val clock: Clock = Clock.System,
    private val certifiedAliases: Map<String, Asset> = emptyMap()
) : ExchangeAdapter {
    private val host = when (exchange) {
        Exchange.NOBITEX -> "https://apiv2.nobitex.ir"
        Exchange.WALLEX -> "https://api.wallex.ir"
        Exchange.TABDEAL -> "https://api1.tabdeal.org"
        Exchange.LBANK -> "https://openapi.lbank.com"
    }

    private suspend fun request(path: String, symbol: String? = null): JsonElement {
        val response = if (exchange == Exchange.LBANK) client.post(host + path) {
            contentType(ContentType.Application.Json)
            val timestamp = clock.now()
            header("ex-timestamp", Math.addExact(Math.multiplyExact(timestamp.epochSeconds, 1_000_000_000L), timestamp.nanosecondsOfSecond.toLong()))
            setBody(buildJsonObject {
                put("category", "spot")
                if (symbol != null) {
                    put("symbol", symbol)
                    put("depth", BookSnapshot.MAX_LEVELS)
                }
            }.toString())
        } else client.get(host + path) {
            if (symbol != null) {
                parameter("symbol", symbol)
                parameter("limit", BookSnapshot.MAX_LEVELS)
            }
        }
        if (response.status.value !in 200..299) throw ExchangeDataException("$exchange HTTP ${response.status.value}")
        val root = Json.parseToJsonElement(response.bodyAsText())
        if (root is JsonObject) when (exchange) {
            Exchange.NOBITEX -> requireData(root.text("status") == "ok", "Nobitex error envelope")
            Exchange.WALLEX -> requireData(root["success"]?.jsonPrimitive?.booleanOrNull == true, "Wallex error envelope")
            Exchange.LBANK -> requireData(root.text("code") == "200", "LBank error envelope: ${root.text("code")}")
            Exchange.TABDEAL -> requireData("code" !in root && "error" !in root, "Tabdeal error envelope")
        }
        return root
    }

    override suspend fun markets(): List<ExchangeMarket> = when (exchange) {
        Exchange.NOBITEX -> request("/v3/orderbook/all").jsonObject.entries.filter { it.key != "status" }.map { (symbol, value) ->
            val quote = listOf("USDT", "IRT").firstOrNull { symbol.endsWith(it) }
                ?: throw ExchangeDataException("Unknown Nobitex quote: $symbol")
            ExchangeMarket(symbol, symbol.removeSuffix(quote), quote, null, value.jsonObject)
        }
        Exchange.WALLEX -> request("/v1/markets").jsonObject.obj("result").obj("symbols").map { (symbol, value) ->
            val o = value.jsonObject
            requireData(o.required("symbol") == symbol, "Wallex symbol mismatch")
            ExchangeMarket(symbol, o.required("baseAsset"), o.required("quoteAsset"),
                o["isActive"]?.jsonPrimitive?.booleanOrNull, o)
        }
        Exchange.TABDEAL -> request("/r/api/v1/exchangeInfo").jsonArray.map { value ->
            val o = value.jsonObject
            ExchangeMarket(o.required("symbol"), o.required("baseAsset"), o.required("quoteAsset"),
                o.required("status") == "TRADING" && o["isSpotTradingAllowed"]?.jsonPrimitive?.booleanOrNull == true, o)
        }
        Exchange.LBANK -> request("/api/v3/market/symbols").jsonObject.obj("data")["list"]!!.jsonArray.map { value ->
            val o = value.jsonObject
            requireData(o.required("category") == "spot", "Non-spot LBank product")
            ExchangeMarket(o.required("symbol"), o.required("baseCoin").uppercase(), o.required("quoteCoin").uppercase(),
                o.required("status") == "online" && o.required("state") == "1", o)
        }
    }.also { markets ->
        requireData(markets.map { it.nativeSymbol }.distinct().size == markets.size, "Duplicate metadata symbols")
    }

    override suspend fun snapshot(market: MarketDefinition, metadata: ExchangeMarket): BookSnapshot {
        requireData(market.exchange == exchange && market.nativeSymbol == metadata.nativeSymbol, "Market identity mismatch")
        val mappedBase = certifiedAliases[metadata.baseToken] ?: Asset.entries.firstOrNull { it.name == metadata.baseToken }
        requireData(mappedBase == market.base, "Uncertified base identity ${metadata.baseToken}")
        val expectedQuote = when {
            market.quote == Currency.USDT -> "USDT"
            exchange == Exchange.WALLEX -> "TMN"
            else -> "IRT"
        }
        requireData(metadata.quoteToken == expectedQuote, "Quote identity mismatch")
        requireData(metadata.trading != false, "Market is paused or unavailable")
        // Endpoint units are explicit in MarketDefinition, never inferred from IRT.
        val root = when (exchange) {
            Exchange.NOBITEX -> request("/v3/orderbook/${market.nativeSymbol}").jsonObject
            Exchange.WALLEX -> request("/v1/depth", market.nativeSymbol).jsonObject.obj("result")
            Exchange.TABDEAL -> request("/r/api/v1/depth", market.nativeSymbol).jsonObject
            Exchange.LBANK -> request("/api/v3/market/depth", market.nativeSymbol).jsonObject.obj("data")
        }
        if (exchange == Exchange.LBANK) requireData(root.required("symbol") == market.nativeSymbol, "Depth symbol mismatch")
        val received = clock.now()
        val timeField = when (exchange) {
            Exchange.NOBITEX -> "lastUpdate"
            Exchange.LBANK -> "snapshotTime"
            else -> null // These REST contracts do not promise an event timestamp.
        }
        val exchangeTime = timeField?.let {
            val millis = root.required(it).toLongOrNull() ?: throw ExchangeDataException("Invalid $it")
            requireData(millis > 0, "Invalid event timestamp")
            Instant.fromEpochMilliseconds(millis)
        }
        fun levels(side: String): List<BookLevel> {
            val array = root[side]?.jsonArray ?: throw ExchangeDataException("Missing $side")
            requireData(array.size in 1..BookSnapshot.MAX_LEVELS, "Empty or oversized $side")
            return array.map { value ->
                val (price, quantity) = if (exchange == Exchange.WALLEX || exchange == Exchange.LBANK) {
                    value.jsonObject.let { it.required("price") to it.required("quantity") }
                } else {
                    val pair = value.jsonArray
                    requireData(pair.size == 2, "Malformed book level")
                    pair[0].jsonPrimitive.content to pair[1].jsonPrimitive.content
                }
                BookLevel(market.sourceUnit.normalize(Decimal.parse(price)).amount, Decimal.parse(quantity))
            }
        }
        // Stable duplicate provenance even where there is no exchange event time or sequence.
        val digest = MessageDigest.getInstance("SHA-256").digest(root.toString().toByteArray())
            .joinToString("") { "%02x".format(it) }
        return BookSnapshot(UUID.randomUUID(), market.id, "${exchange.name}:$digest", exchangeTime, received,
            levels(if (exchange == Exchange.WALLEX) "bid" else "bids"),
            levels(if (exchange == Exchange.WALLEX) "ask" else "asks"))
    }
}

object ExchangeAdapters {
    val enabled: List<Exchange> = Exchange.entries.toList()
    fun create(exchange: Exchange, client: HttpClient, clock: Clock = Clock.System,
               certifiedAliases: Map<String, Asset> = emptyMap()): ExchangeAdapter =
        OfficialDepthAdapter(exchange, client, clock, certifiedAliases.toMap())
    fun parse(name: String): Exchange = enabled.firstOrNull { it.name.equals(name, true) }
        ?: throw IllegalArgumentException("Exchange is outside the launch allowlist: $name")
}

private fun requireData(valid: Boolean, message: String) { if (!valid) throw ExchangeDataException(message) }
private fun JsonObject.text(name: String): String? = (this[name] as? JsonPrimitive)?.contentOrNull
private fun JsonObject.required(name: String): String = text(name)?.takeIf { it.isNotBlank() }
    ?: throw ExchangeDataException("Missing $name")
private fun JsonObject.obj(name: String): JsonObject = this[name] as? JsonObject ?: throw ExchangeDataException("Missing $name")
