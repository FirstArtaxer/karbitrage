package com.artaxer.persistence

import com.artaxer.market.Decimal
import com.artaxer.market.HistoryPage
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import java.sql.Statement
import javax.sql.DataSource

/** Last-trade prices are reference observations, never executable order books. Times are UTC. */
data class PriceObservation(val symbol: String, val price: Decimal, val exchange: String, val dateTime: LocalDateTime)
data class ObservationPage(val prices: List<PriceObservation>, val nextCursor: Long?)

class PriceRepository(private val dataSource: DataSource) {
    fun save(exchange: String, prices: Map<String, Decimal>, dateTime: LocalDateTime) {
        require(exchange.isNotBlank() && exchange.length <= 100)
        require(prices.isNotEmpty())
        require(prices.keys.all { it.matches(Regex("[A-Z0-9]{1,32}")) })
        require(prices.values.all { it.value.signum() > 0 })
        dataSource.transaction { connection ->
            val id = connection.prepareStatement(
                "INSERT INTO price_batch(exchange,observed_at) VALUES (?,?)",
                Statement.RETURN_GENERATED_KEYS
            ).use { statement ->
                statement.queryTimeout = 5
                statement.setString(1, exchange)
                statement.instant(2, dateTime.toInstant(TimeZone.UTC))
                statement.executeUpdate()
                statement.generatedKeys.use { rows -> check(rows.next()); rows.getLong(1) }
            }
            connection.query("INSERT INTO price_point(batch_id,symbol,price) VALUES (?,?,?)") { statement ->
                prices.forEach { (symbol, price) ->
                    statement.setLong(1, id)
                    statement.setString(2, symbol)
                    statement.setBigDecimal(3, price.value)
                    statement.addBatch()
                }
                statement.executeBatch()
            }
        }
    }

    fun history(from: LocalDateTime, to: LocalDateTime, symbol: String, page: HistoryPage): ObservationPage {
        require(from <= to)
        return dataSource.transaction { connection ->
            connection.query("""
                SELECT b.id,b.exchange,b.observed_at,p.symbol,p.price
                FROM price_batch b JOIN price_point p ON p.batch_id=b.id
                WHERE b.observed_at >= ? AND b.observed_at <= ? AND p.symbol=? AND b.id < ?
                ORDER BY b.id DESC LIMIT ?
            """.trimIndent()) { statement ->
                statement.instant(1, from.toInstant(TimeZone.UTC))
                statement.instant(2, to.toInstant(TimeZone.UTC))
                statement.setString(3, symbol.uppercase())
                statement.setLong(4, page.beforeId ?: Long.MAX_VALUE)
                statement.setInt(5, page.limit + 1)
                statement.executeQuery().use { rows ->
                    val points = buildList {
                        while (rows.next()) add(rows.getLong("id") to PriceObservation(
                            rows.getString("symbol"), Decimal.of(rows.getBigDecimal("price")), rows.getString("exchange"),
                            rows.instant("observed_at")!!.toLocalDateTime(TimeZone.UTC)
                        ))
                    }
                    ObservationPage(points.take(page.limit).map { it.second },
                        if (points.size > page.limit) points[page.limit - 1].first else null)
                }
            }
        }
    }

    fun latest(): List<PriceObservation> = dataSource.transaction { connection ->
        connection.query("""
            SELECT b.exchange,b.observed_at,p.symbol,p.price FROM price_batch b
            JOIN price_point p ON p.batch_id=b.id
            WHERE NOT EXISTS (SELECT 1 FROM price_batch newer WHERE newer.exchange=b.exchange
                AND (newer.observed_at > b.observed_at
                    OR (newer.observed_at=b.observed_at AND newer.id > b.id)))
            ORDER BY b.exchange,p.symbol
        """.trimIndent()) { statement ->
            statement.executeQuery().use { rows -> buildList {
                while (rows.next()) add(PriceObservation(
                    rows.getString("symbol"), Decimal.of(rows.getBigDecimal("price")), rows.getString("exchange"),
                    rows.instant("observed_at")!!.toLocalDateTime(TimeZone.UTC)
                ))
            } }
        }
    }
}
