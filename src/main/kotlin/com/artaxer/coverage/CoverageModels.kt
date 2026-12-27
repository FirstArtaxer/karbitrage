package com.artaxer.coverage

import kotlinx.datetime.Instant
import kotlinx.serialization.Serializable

/**
 * Canonical quote currency. TOMAN is the display/accounting unit; a venue may expose the local
 * currency as Rial (IRT, where 1 TOMAN = 10 IRR), which is normalised later, not here.
 */
enum class QuoteCurrency {
    TOMAN, USDT
}

/**
 * A launch coin and the venue base-asset tokens that denote it. Ticker text alone is not a
 * reliable identity, so each coin lists the accepted native tokens. For example Toncoin is now
 * listed as GRAM on some venues, so the TON slot accepts both.
 */
@Serializable
data class CoinSpec(
    val canonical: String,
    val display: String,
    val aliases: List<String>
) {
    fun matches(base: String?): Boolean =
        base != null && aliases.any { it.equals(base, ignoreCase = true) }
}

/**
 * The result of probing one (coin, exchange, quote) market. Monetary values are kept as strings
 * to preserve the venue's decimals; nothing is passed through Double.
 *
 * [error] classifies a transport/parse failure; [note] carries a non-fatal observation (e.g. a
 * missing market or a unit that still needs verification).
 */
@Serializable
data class MarketBook(
    val present: Boolean,
    val nativeSymbol: String? = null,
    val nativeBase: String? = null,
    val nativeQuote: String? = null,
    val sourceUnit: String? = null,
    val trading: Boolean? = null,
    val bidLevels: Int? = null,
    val askLevels: Int? = null,
    val bestBid: String? = null,
    val bestAsk: String? = null,
    val snapshot: Instant,
    val note: String? = null,
    val error: String? = null,
    val depthError: String? = null
) {
    /**
     * A market counts as usable only when it exists, loaded without a transport/parse error, is
     * not explicitly halted, and (when depth was requested) its book was read successfully.
     */
    val usable: Boolean get() = present && error == null && depthError == null && trading != false
}

@Serializable
data class CoverageEntry(
    val coin: CoinSpec,
    val exchange: String,
    val quote: QuoteCurrency,
    val book: MarketBook
)

@Serializable
data class CoverageSummary(
    val expected: Int,
    val present: Int,
    val missing: Int,
    val halted: Int,
    val depthFailures: Int,
    val errors: Int,
    val gaps: List<String>
)

@Serializable
data class CoverageReport(
    val generatedAt: Instant,
    val source: String,
    val includeDepth: Boolean,
    val coins: List<CoinSpec>,
    val exchanges: List<String>,
    val entries: List<CoverageEntry>,
    val summary: CoverageSummary
)
