package com.artaxer.persistence

import com.artaxer.DatabaseConfig
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.flywaydb.core.Flyway
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.transactions.TransactionManager
import java.io.Closeable

/** Owns the pool and completes migrations before exposing a database to application services. */
class DatabaseRuntime private constructor(val dataSource: HikariDataSource) : Closeable {
    val database: Database = Database.connect(dataSource)

    override fun close() {
        TransactionManager.closeAndUnregister(database)
        dataSource.close()
    }

    companion object {
        fun open(config: DatabaseConfig): DatabaseRuntime {
            val pool = HikariDataSource(HikariConfig().apply {
                jdbcUrl = config.url
                username = config.user
                password = config.password
                driverClassName = config.driver
                maximumPoolSize = config.maximumPoolSize
                minimumIdle = 0
                connectionTimeout = 3_000
                validationTimeout = 1_000
                initializationFailTimeout = 5_000
                poolName = "karbitrage-database"
                if (config.url.startsWith("jdbc:postgresql:")) {
                    addDataSourceProperty("connectTimeout", "3")
                    addDataSourceProperty("socketTimeout", "5")
                    addDataSourceProperty("ApplicationName", "karbitrage")
                }
            })
            try {
                Flyway.configure()
                    .dataSource(pool)
                    .locations("classpath:db/migration")
                    .cleanDisabled(true)
                    .load()
                    .migrate()
                return DatabaseRuntime(pool)
            } catch (e: Exception) {
                pool.close()
                throw e
            }
        }

    }
}
