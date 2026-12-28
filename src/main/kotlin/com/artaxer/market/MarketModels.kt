package com.artaxer.market

import kotlinx.datetime.Instant
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import java.math.BigDecimal
import java.util.UUID

/** Exact values supported by the NUMERIC(38,18) storage contract. No rounding on input. */
@Serializable(with = DecimalSerializer::class)
@JvmInline
value class Decimal private constructor(val value: BigDecimal) {
    companion object {
        fun parse(text: String): Decimal = of(text.toBigDecimal())
        fun of(value: BigDecimal): Decimal {
            val normalized = value.stripTrailingZeros()
            require(normalized.scale() <= 18 && normalized.precision().toLong() - normalized.scale().toLong() <= 20) {
                "Decimal exceeds NUMERIC(38,18) precision"
            }
            return Decimal(normalized)
        }
    }

    override fun toString(): String = value.toPlainString()
}

object DecimalSerializer : KSerializer<Decimal> {
    override val descriptor = PrimitiveSerialDescriptor("Decimal", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: Decimal) = encoder.encodeString(value.toString())
    override fun deserialize(decoder: Decoder) = Decimal.parse(decoder.decodeString())
}

@Serializable
enum class Currency { TOMAN, USDT }

enum class Asset { BTC, ETH, SOL, XRP, DOGE, TON, TRX, ADA, LTC, UNI, PUMP, LINK, USDT }

enum class Exchange { NOBITEX, WALLEX, TABDEAL, LBANK }

/** Units are configured per endpoint, never inferred from an exchange's IRT/RLS ticker. */
enum class PriceUnit(val currency: Currency) {
    TOMAN(Currency.TOMAN), IRR(Currency.TOMAN), USDT(Currency.USDT);

    fun normalize(amount: Decimal): Money = Money(
        if (this == IRR) Decimal.of(amount.value.movePointLeft(1)) else amount,
        currency
    )
}

@Serializable
data class Money(val amount: Decimal, val currency: Currency)

data class ConfigurationVersion(val id: UUID, val effectiveAt: Instant, val description: String) {
    init { require(description.isNotBlank()) }
}

/** Price ticks and minimum notionals are expressed in the normalized quote currency. */
data class MarketRules(
    val quantityStep: Decimal,
    val priceTick: Decimal,
    val minimumQuantity: Decimal,
    val minimumNotional: Decimal,
    val takerFeeRate: Decimal
) {
    init {
        require(quantityStep.value.signum() > 0 && priceTick.value.signum() > 0)
        require(minimumQuantity.value.signum() >= 0 && minimumNotional.value.signum() >= 0)
        require(takerFeeRate.value.signum() >= 0 && takerFeeRate.value < BigDecimal.ONE)
    }
}

data class MarketDefinition(
    val id: UUID,
    val configVersion: UUID,
    val exchange: Exchange,
    val base: Asset,
    val quote: Currency,
    val nativeSymbol: String,
    val sourceUnit: PriceUnit,
    val rules: MarketRules
) {
    init {
        require(nativeSymbol.isNotBlank() && nativeSymbol.length <= 64)
        require(sourceUnit.currency == quote) { "Source unit and canonical quote differ" }
        require(exchange != Exchange.LBANK || quote == Currency.USDT) { "LBank supports USDT only" }
        require(!(base == Asset.USDT && quote == Currency.USDT)) { "Base and quote must differ" }
    }
}

data class BookLevel(val price: Decimal, val quantity: Decimal) {
    init { require(price.value.signum() > 0 && quantity.value.signum() > 0) }
}

/** Prices are already normalized into the market's quote currency. Lists are immutable copies. */
class BookSnapshot(
    val id: UUID,
    val marketId: UUID,
    val sourceReference: String,
    val exchangeTime: Instant?,
    val receivedAt: Instant,
    bids: List<BookLevel>,
    asks: List<BookLevel>
) {
    val bids: List<BookLevel> = bids.toList()
    val asks: List<BookLevel> = asks.toList()

    init {
        require(sourceReference.isNotBlank() && sourceReference.length <= 200)
        require(this.bids.isNotEmpty() && this.asks.isNotEmpty()) { "A book needs both sides" }
        require(this.bids.size <= MAX_LEVELS && this.asks.size <= MAX_LEVELS)
        require(this.bids.zipWithNext().all { (a, b) -> a.price.value > b.price.value })
        require(this.asks.zipWithNext().all { (a, b) -> a.price.value < b.price.value })
        require(this.bids.first().price.value < this.asks.first().price.value) { "Crossed or locked book" }
    }

    companion object { const val MAX_LEVELS = 200 }
}

@Serializable
data class CalculationCosts(
    val buyCost: Decimal,
    val sellProceeds: Decimal,
    val buyFee: Decimal,
    val sellFee: Decimal,
    val rebalance: Decimal,
    val executionBuffer: Decimal
) {
    init {
        require(listOf(buyCost, sellProceeds, buyFee, sellFee, rebalance, executionBuffer)
            .all { it.value.signum() >= 0 })
    }

    fun netProfit(): Decimal = Decimal.of(
        sellProceeds.value - buyCost.value - buyFee.value - sellFee.value -
                rebalance.value - executionBuffer.value
    )
}

enum class TransitionKind { CREATED, UPDATED, EXPIRED }

/** Audit input for the future calculator. This record never places orders. */
data class OpportunityTransition(
    val id: UUID,
    val opportunityId: UUID,
    val revision: Long,
    val kind: TransitionKind,
    val configVersion: UUID,
    val buySnapshot: UUID,
    val sellSnapshot: UUID,
    val quantity: Decimal,
    val currency: Currency,
    val costs: CalculationCosts,
    val occurredAt: Instant
) {
    init {
        require(revision > 0 && quantity.value.signum() > 0)
        require(buySnapshot != sellSnapshot)
    }
}

data class HistoryPage(val beforeId: Long? = null, val limit: Int = 100) {
    init {
        require(beforeId == null || beforeId > 0)
        require(limit in 1..500) { "Page limit must be between 1 and 500" }
    }
}

data class StoredSnapshot(val cursor: Long, val snapshot: BookSnapshot)
