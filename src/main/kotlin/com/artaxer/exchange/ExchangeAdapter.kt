package com.artaxer.exchange

import com.artaxer.market.*
import kotlinx.serialization.json.JsonObject

/** Raw filters/fees are retained; callers supply certified market rules and source units. */
data class ExchangeMarket(
    val nativeSymbol: String,
    val baseToken: String,
    val quoteToken: String,
    val trading: Boolean?,
    val raw: JsonObject
)

interface ExchangeAdapter {
    val exchange: Exchange
    suspend fun markets(): List<ExchangeMarket>
    suspend fun snapshot(market: MarketDefinition, metadata: ExchangeMarket): BookSnapshot
    val supportsStreaming: Boolean get() = false
}

/** Invalid identity, schema, status or depth stays visible to the caller. */
class ExchangeDataException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

data class RequiredBook(val exchange: Exchange, val base: Asset, val quote: Currency)

/** Required coverage, not an assertion that the markets are currently listed. */
object LaunchMarkets {
    val required: List<RequiredBook> = Exchange.entries.flatMap { venue ->
        val quotes = if (venue == Exchange.LBANK) listOf(Currency.USDT) else Currency.entries
        Asset.entries.filter { it != Asset.USDT }.flatMap { base ->
            quotes.map { RequiredBook(venue, base, it) }
        } + if (venue != Exchange.LBANK) listOf(RequiredBook(venue, Asset.USDT, Currency.TOMAN)) else emptyList()
    }
}
