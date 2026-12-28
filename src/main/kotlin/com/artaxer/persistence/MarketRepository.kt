package com.artaxer.persistence

import com.artaxer.market.*
import kotlinx.datetime.Instant
import kotlinx.serialization.json.Json
import java.sql.Connection
import java.util.UUID
import javax.sql.DataSource

/** Blocking JDBC operations: call on Dispatchers.IO from coroutine/application code. */
class MarketRepository(private val dataSource: DataSource) {
    fun saveConfiguration(version: ConfigurationVersion) = dataSource.transaction { connection ->
        connection.query("INSERT INTO configuration_version(id,effective_at,description) VALUES (?,?,?)") { statement ->
            statement.setObject(1, version.id)
            statement.instant(2, version.effectiveAt)
            statement.setString(3, version.description)
            statement.executeUpdate()
        }
    }

    fun saveMarket(market: MarketDefinition) = dataSource.transaction { connection ->
        connection.query("""
            INSERT INTO market(id,config_version,exchange,base_asset,quote_currency,native_symbol,source_unit,
                quantity_step,price_tick,minimum_quantity,minimum_notional,taker_fee_rate)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
        """.trimIndent()) { statement ->
            statement.setObject(1, market.id)
            statement.setObject(2, market.configVersion)
            statement.setString(3, market.exchange.name)
            statement.setString(4, market.base.name)
            statement.setString(5, market.quote.name)
            statement.setString(6, market.nativeSymbol)
            statement.setString(7, market.sourceUnit.name)
            listOf(market.rules.quantityStep, market.rules.priceTick, market.rules.minimumQuantity,
                market.rules.minimumNotional, market.rules.takerFeeRate).forEachIndexed { index, value ->
                statement.setBigDecimal(index + 8, value.value)
            }
            statement.executeUpdate()
        }
    }

    fun saveSnapshot(snapshot: BookSnapshot) = dataSource.transaction { connection ->
        connection.query("""
            INSERT INTO book_snapshot(id,market_id,source_reference,exchange_time,received_at) VALUES (?,?,?,?,?)
        """.trimIndent()) { statement ->
            statement.setObject(1, snapshot.id)
            statement.setObject(2, snapshot.marketId)
            statement.setString(3, snapshot.sourceReference)
            statement.instant(4, snapshot.exchangeTime)
            statement.instant(5, snapshot.receivedAt)
            statement.executeUpdate()
        }
        connection.query("INSERT INTO book_level(snapshot_id,side,level_index,price,quantity) VALUES (?,?,?,?,?)") { statement ->
            listOf("BID" to snapshot.bids, "ASK" to snapshot.asks).forEach { (side, levels) ->
                levels.forEachIndexed { index, level ->
                    statement.setObject(1, snapshot.id)
                    statement.setString(2, side)
                    statement.setInt(3, index)
                    statement.setBigDecimal(4, level.price.value)
                    statement.setBigDecimal(5, level.quantity.value)
                    statement.addBatch()
                }
            }
            statement.executeBatch()
        }
    }

    /** Cursor order is ingest order, independent of exchange clock skew or identical timestamps. */
    fun history(marketId: UUID, page: HistoryPage = HistoryPage()): List<StoredSnapshot> =
        dataSource.transaction(Connection.TRANSACTION_REPEATABLE_READ) { connection ->
            val headers = connection.query("""
                SELECT cursor_id,id,source_reference,exchange_time,received_at FROM book_snapshot
                WHERE market_id=? AND cursor_id < ? ORDER BY cursor_id DESC LIMIT ?
            """.trimIndent()) { statement ->
                statement.setObject(1, marketId)
                statement.setLong(2, page.beforeId ?: Long.MAX_VALUE)
                statement.setInt(3, page.limit)
                statement.executeQuery().use { rows -> buildList {
                    while (rows.next()) add(SnapshotHeader(
                        rows.getLong("cursor_id"), rows.uuid("id"), rows.getString("source_reference"),
                        rows.instant("exchange_time"), rows.instant("received_at")!!
                    ))
                } }
            }
            if (headers.isEmpty()) return@transaction emptyList()
            val bids = mutableMapOf<UUID, MutableList<BookLevel>>()
            val asks = mutableMapOf<UUID, MutableList<BookLevel>>()
            val placeholders = headers.joinToString(",") { "?" }
            connection.query("""
                SELECT snapshot_id,side,price,quantity FROM book_level WHERE snapshot_id IN ($placeholders)
                ORDER BY snapshot_id,side,level_index
            """.trimIndent()) { statement ->
                headers.forEachIndexed { index, header -> statement.setObject(index + 1, header.id) }
                statement.executeQuery().use { rows ->
                    while (rows.next()) {
                        val sides = if (rows.getString("side") == "BID") bids else asks
                        sides.getOrPut(rows.uuid("snapshot_id")) { mutableListOf() }.add(
                            BookLevel(Decimal.of(rows.getBigDecimal("price")), Decimal.of(rows.getBigDecimal("quantity")))
                        )
                    }
                }
            }
            headers.map { header -> StoredSnapshot(header.cursor, BookSnapshot(
                header.id, marketId, header.sourceReference, header.exchangeTime, header.receivedAt,
                bids[header.id].orEmpty(), asks[header.id].orEmpty()
            )) }
        }

    fun latest(marketId: UUID): BookSnapshot? = history(marketId, HistoryPage(limit = 1)).firstOrNull()?.snapshot

    fun appendTransition(transition: OpportunityTransition) = dataSource.transaction { connection ->
        connection.query("""
            SELECT m.config_version,m.base_asset,m.quote_currency,m.exchange FROM book_snapshot b
            JOIN market m ON m.id=b.market_id WHERE b.id IN (?,?)
        """.trimIndent()) { statement ->
            statement.setObject(1, transition.buySnapshot)
            statement.setObject(2, transition.sellSnapshot)
            statement.executeQuery().use { rows ->
                val bases = mutableSetOf<String>()
                val exchanges = mutableSetOf<String>()
                var count = 0
                while (rows.next()) {
                    require(rows.uuid("config_version") == transition.configVersion)
                    require(rows.getString("quote_currency") == transition.currency.name)
                    bases += rows.getString("base_asset")
                    exchanges += rows.getString("exchange")
                    count++
                }
                require(count == 2 && bases.size == 1 && exchanges.size == 2) { "Incompatible opportunity inputs" }
            }
        }
        connection.query("""
            INSERT INTO opportunity_transition(id,opportunity_id,revision,kind,config_version,buy_snapshot,
                sell_snapshot,quantity,currency,net_profit,costs_json,occurred_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
        """.trimIndent()) { statement ->
            statement.setObject(1, transition.id)
            statement.setObject(2, transition.opportunityId)
            statement.setLong(3, transition.revision)
            statement.setString(4, transition.kind.name)
            statement.setObject(5, transition.configVersion)
            statement.setObject(6, transition.buySnapshot)
            statement.setObject(7, transition.sellSnapshot)
            statement.setBigDecimal(8, transition.quantity.value)
            statement.setString(9, transition.currency.name)
            statement.setBigDecimal(10, transition.costs.netProfit().value)
            statement.setString(11, Json.encodeToString(CalculationCosts.serializer(), transition.costs))
            statement.instant(12, transition.occurredAt)
            statement.executeUpdate()
        }
    }

    /** A bounded batch; audit-referenced snapshots are retained until their transitions expire. */
    fun prune(snapshotBefore: Instant, transitionBefore: Instant, batchSize: Int = 1_000): RetentionResult {
        require(batchSize in 1..5_000)
        require(transitionBefore <= snapshotBefore)
        return dataSource.transaction { connection ->
            val transitions = connection.query("""
                DELETE FROM opportunity_transition WHERE id IN (
                    SELECT id FROM opportunity_transition WHERE occurred_at < ? ORDER BY occurred_at,id LIMIT ?)
            """.trimIndent()) { statement ->
                statement.instant(1, transitionBefore)
                statement.setInt(2, batchSize)
                statement.executeUpdate()
            }
            val snapshots = connection.query("""
                DELETE FROM book_snapshot WHERE cursor_id IN (
                    SELECT b.cursor_id FROM book_snapshot b WHERE b.received_at < ?
                    AND NOT EXISTS (SELECT 1 FROM opportunity_transition t WHERE t.buy_snapshot=b.id OR t.sell_snapshot=b.id)
                    ORDER BY b.cursor_id LIMIT ?)
            """.trimIndent()) { statement ->
                statement.instant(1, snapshotBefore)
                statement.setInt(2, batchSize)
                statement.executeUpdate()
            }
            RetentionResult(snapshots, transitions)
        }
    }

    private data class SnapshotHeader(
        val cursor: Long, val id: UUID, val sourceReference: String,
        val exchangeTime: Instant?, val receivedAt: Instant
    )
}

data class RetentionResult(val snapshots: Int, val transitions: Int)
