package com.artaxer.service

import com.artaxer.AppDatabase
import com.artaxer.market.Decimal
import com.artaxer.market.HistoryPage
import com.artaxer.persistence.PriceObservation
import com.artaxer.persistence.PriceRepository
import com.artaxer.service.event.EventHandler
import com.artaxer.service.event.ExchangePriceEvent
import io.ktor.util.logging.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.serializers.LocalDateTimeIso8601Serializer
import kotlinx.serialization.Serializable
import kotlin.math.abs
import kotlin.math.roundToInt

@Serializable
data class CryptoDto(
    val symbol: String,
    val price: Double,
    val exchange: String,
    @Serializable(with = LocalDateTimeIso8601Serializer::class)
    val dateTime: LocalDateTime
)

data class PriceHistoryPage(val prices: List<CryptoDto>, val nextCursor: Long?)

/** Last-trade observations; order books use MarketRepository separately. */
class CryptoService(
    private val prices: PriceRepository = PriceRepository(AppDatabase.dataSource)
) : EventHandler<ExchangePriceEvent> {
    private val logger = KtorSimpleLogger("com.artaxer.service.CryptoService")

    suspend fun getPricesHistory(
        fromDateTime: LocalDateTime, toDateTime: LocalDateTime, symbol: String,
        limit: Int = 100, before: Long? = null
    ): PriceHistoryPage = withContext(Dispatchers.IO) {
        val page = prices.history(fromDateTime, toDateTime, symbol, HistoryPage(before, limit))
        PriceHistoryPage(page.prices.map { it.toDto() }, page.nextCursor)
    }

    suspend fun getLatestPrices(): List<CryptoDto> = withContext(Dispatchers.IO) {
        prices.latest().map { it.toDto() }
    }

    override suspend fun handle(event: ExchangePriceEvent) {
        try {
            // Transitional adapters supply Double. Precision already lost there cannot be recovered;
            // the new market-domain/adapter path accepts exact source strings instead.
            withContext(Dispatchers.IO) {
                prices.save(event.name, event.prices.mapValues { Decimal.of(it.value.toBigDecimal()) }, event.dateTime)
            }
            logger.info("${event.name} saved!")
            event.prices.forEach { (symbol, price) ->
                PriceBroker.produce(CryptoDto(symbol, price, event.name, event.dateTime.truncateToMinute()))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error("${event.name} could not be saved", e)
        }
    }

    private fun PriceObservation.toDto() =
        CryptoDto(symbol, price.value.toDouble(), exchange, dateTime.truncateToMinute())
}

/**
 * Extension function for kotlinx.datetime.LocalDateTime which sets seconds and nanoseconds to 00.
 */
fun LocalDateTime.truncateToMinute(): LocalDateTime {
    return LocalDateTime(
        this.year,
        this.month,
        this.dayOfMonth,
        this.hour,
        this.minute,
        0,
        0
    )
}
fun Map<String, Double>.parseToString() = this.entries.joinToString(",")
/**
 * Extension function to calculate the margins between different exchanges.
 *
 * @receiver List<CryptoDto> A list of CryptoDto objects representing the cryptocurrency data.
 * @return List<CryptoMarginDto> A list of CryptoMarginDto objects representing the calculated margins.
 *
 * @throws IllegalArgumentException if the list contains multiple symbols.
 *
 * Time Complexity: O(n log n + k^2), where n is the number of CryptoDto objects and
 * k is the maximum size of any group with the same symbol and dateTime.
 */
fun List<CryptoDto>.buildMargins(): List<CryptoMarginDto> {
    if (this.isEmpty()) return emptyList()

    val symbol = this.first().symbol
    if (this.any { it.symbol != symbol }) {
        throw IllegalArgumentException("All CryptoDto objects must have the same symbol")
    }

    val margins = mutableListOf<CryptoMarginDto>()

    // Sort by dateTime
    val sortedDtos = this.sortedWith(compareBy { it.dateTime })

    var start = 0
    while (start < sortedDtos.size) {
        val dateTime = sortedDtos[start].dateTime
        var end = start

        // Find the range of elements with the same dateTime
        while (end < sortedDtos.size && sortedDtos[end].dateTime == dateTime) {
            end++
        }

        // Calculate margins for the current range
        for (i in start until end) {
            for (j in i + 1 until end) {
                val dto1 = sortedDtos[i]
                val dto2 = sortedDtos[j]

                val margin = (abs(dto1.price - dto2.price) * 100).roundToInt() / 100.0
                val percentMargin = ((margin / ((dto1.price + dto2.price) / 2)) * 100 * 100).roundToInt() / 100.0

                margins.add(
                    CryptoMarginDto(
                        exchange1 = dto1.exchange,
                        exchange2 = dto2.exchange,
                        margin = margin,
                        percentMargin = percentMargin,
                        dateTime = dateTime
                    )
                )
            }
        }

        start = end
    }

    return margins
}
@Serializable
data class CryptoMarginDto(
    val exchange1: String,
    val exchange2: String,
    val margin: Double,
    val percentMargin: Double,
    val dateTime: LocalDateTime
)
@Serializable
data class CryptoDtoWithCryptoMarginDto(val prices: List<CryptoDto>) {
    val margins = this.prices.buildMargins()
}
fun List<CryptoDto>.addCryptoMarginDto() = CryptoDtoWithCryptoMarginDto(prices = this)
