package com.artaxer.persistence

import com.artaxer.DatabaseConfig
import com.artaxer.market.*
import kotlinx.datetime.Instant
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.Json
import org.junit.After
import java.util.UUID
import kotlin.test.*

/** The same behavioral contract runs on H2 and real PostgreSQL. */
abstract class StorageContract {
    protected abstract fun newConfig(): DatabaseConfig
    private val runtimes = mutableListOf<DatabaseRuntime>()
    private val now = Instant.parse("2026-12-28T10:20:30.123456Z")
    private val configId = UUID.randomUUID()

    private fun open(config: DatabaseConfig = newConfig()) = DatabaseRuntime.open(config).also { runtimes += it }

    @After fun closePools() { runtimes.asReversed().forEach { it.close() } }

    private fun catalog(runtime: DatabaseRuntime): Pair<MarketRepository, MarketDefinition> {
        val repository = MarketRepository(runtime.dataSource)
        repository.saveConfiguration(ConfigurationVersion(configId, now, "Verified test fee configuration"))
        val market = market(Exchange.NOBITEX)
        repository.saveMarket(market)
        return repository to market
    }

    private fun market(exchange: Exchange) = MarketDefinition(
        UUID.randomUUID(), configId, exchange, Asset.UNI, Currency.TOMAN, "UNIIRT", PriceUnit.IRR,
        MarketRules(Decimal.parse("0.000001"), Decimal.parse("0.1"), Decimal.parse("0.001"),
            Decimal.parse("10000"), Decimal.parse("0.002"))
    )

    private fun snapshot(market: MarketDefinition, reference: String = UUID.randomUUID().toString()) = BookSnapshot(
        UUID.randomUUID(), market.id, reference, now, now,
        listOf(BookLevel(Decimal.parse("600000.123456789012345678"), Decimal.parse("0.000000000000000001"))),
        listOf(BookLevel(Decimal.parse("610000.123456789012345678"), Decimal.parse("123456789.123456789012345678")))
    )

    @Test fun `fresh migration is repeatable and pool is bounded`() {
        val config = newConfig()
        val runtime = open(config)
        open(config)
        assertEquals(5, runtime.dataSource.maximumPoolSize)
        runtime.dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("""SELECT COUNT(*) FROM "flyway_schema_history" WHERE "success"=true AND "type"='SQL'""").use {
                    assertTrue(it.next()); assertEquals(1, it.getInt(1))
                }
            }
        }
    }

    @Test fun `snapshots round trip exact decimals UTC times and native provenance`() {
        val runtime = open()
        val (repository, market) = catalog(runtime)
        val input = snapshot(market)
        repository.saveSnapshot(input)
        val actual = repository.latest(market.id)!!
        assertEquals(input.id, actual.id)
        assertEquals(input.sourceReference, actual.sourceReference)
        assertEquals(now, actual.exchangeTime)
        assertEquals(now, actual.receivedAt)
        assertEquals(input.bids, actual.bids)
        assertEquals(input.asks, actual.asks)
    }

    @Test fun `history cursor does not duplicate or skip snapshots with equal timestamps`() {
        val (repository, market) = catalog(open())
        val inputs = (1..5).map { snapshot(market, "update-$it") }
        inputs.forEach { repository.saveSnapshot(it) }
        val first = repository.history(market.id, HistoryPage(limit = 2))
        val second = repository.history(market.id, HistoryPage(first.last().cursor, 2))
        val third = repository.history(market.id, HistoryPage(second.last().cursor, 2))
        assertEquals(inputs.reversed().map { it.id }, (first + second + third).map { it.snapshot.id })
    }

    @Test fun `duplicate source reference is rejected without overwriting history`() {
        val (repository, market) = catalog(open())
        val original = snapshot(market, "update-1")
        repository.saveSnapshot(original)
        assertFails { repository.saveSnapshot(snapshot(market, "update-1")) }
        assertEquals(listOf(original.id), repository.history(market.id).map { it.snapshot.id })
    }

    @Test fun `audit stores reproducible costs and retention protects referenced books`() {
        val runtime = open()
        val (repository, buyMarket) = catalog(runtime)
        val sellMarket = market(Exchange.WALLEX)
        repository.saveMarket(sellMarket)
        val buy = snapshot(buyMarket)
        val sell = snapshot(sellMarket)
        listOf(buy, sell, snapshot(buyMarket)).forEach { repository.saveSnapshot(it) }
        val costs = CalculationCosts(
            Decimal.parse("6000000"), Decimal.parse("6100000"), Decimal.parse("12000"),
            Decimal.parse("12200"), Decimal.parse("0"), Decimal.parse("10000")
        )
        repository.appendTransition(OpportunityTransition(
            UUID.randomUUID(), UUID.randomUUID(), 1, TransitionKind.CREATED, configId,
            buy.id, sell.id, Decimal.parse("10"), Currency.TOMAN, costs, now
        ))
        runtime.dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT net_profit,costs_json FROM opportunity_transition").use { rows ->
                    assertTrue(rows.next())
                    assertEquals(Decimal.parse("65800"), Decimal.of(rows.getBigDecimal("net_profit")))
                    assertEquals(costs, Json.decodeFromString(CalculationCosts.serializer(), rows.getString("costs_json")))
                }
            }
        }
        assertEquals(RetentionResult(1, 0), repository.prune(
            Instant.parse("2026-12-29T00:00:00Z"), Instant.parse("2026-12-27T00:00:00Z")))
        assertEquals(buy.id, repository.latest(buyMarket.id)!!.id)
        assertEquals(RetentionResult(2, 1), repository.prune(
            Instant.parse("2026-12-30T00:00:00Z"), Instant.parse("2026-12-29T00:00:00Z")))
        assertNull(repository.latest(buyMarket.id))
    }

    @Test fun `price history uses exact symbols and bounded nonoverlapping pages`() {
        val runtime = open()
        val repository = PriceRepository(runtime.dataSource)
        val time = LocalDateTime.parse("2026-12-28T00:00:00")
        repeat(3) { repository.save("exchange", mapOf("BTC" to Decimal.parse("100"), "BTCX" to Decimal.parse("200")), time) }
        val page = repository.history(time, time, "btc", HistoryPage(limit = 2))
        assertEquals(2, page.prices.size)
        assertTrue(page.prices.all { it.symbol == "BTC" })
        val last = repository.history(time, time, "BTC", HistoryPage(page.nextCursor, 2))
        assertEquals(1, last.prices.size)
        assertNull(last.nextCursor)
    }
}
