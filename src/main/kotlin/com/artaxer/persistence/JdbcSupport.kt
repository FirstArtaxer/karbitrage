package com.artaxer.persistence

import kotlinx.datetime.Instant
import kotlinx.datetime.toJavaInstant
import kotlinx.datetime.toKotlinInstant
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Types
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import javax.sql.DataSource

internal fun <T> DataSource.transaction(
    isolation: Int = Connection.TRANSACTION_READ_COMMITTED,
    block: (Connection) -> T
): T = connection.use { connection ->
    connection.transactionIsolation = isolation
    connection.autoCommit = false
    try {
        block(connection).also { connection.commit() }
    } catch (e: Throwable) {
        try { connection.rollback() } catch (rollback: Exception) { e.addSuppressed(rollback) }
        throw e
    }
}

internal fun <T> Connection.query(sql: String, block: (PreparedStatement) -> T): T =
    prepareStatement(sql).use { statement -> statement.queryTimeout = 5; block(statement) }

internal fun PreparedStatement.instant(index: Int, instant: Instant?) {
    if (instant == null) setNull(index, Types.TIMESTAMP_WITH_TIMEZONE)
    else setObject(index, OffsetDateTime.ofInstant(instant.toJavaInstant(), ZoneOffset.UTC))
}

internal fun ResultSet.instant(column: String): Instant? =
    getObject(column, OffsetDateTime::class.java)?.toInstant()?.toKotlinInstant()

internal fun ResultSet.uuid(column: String): UUID = getObject(column, UUID::class.java)
