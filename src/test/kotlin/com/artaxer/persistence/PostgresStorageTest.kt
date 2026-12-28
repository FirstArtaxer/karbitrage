package com.artaxer.persistence

import com.artaxer.DatabaseConfig
import org.junit.ClassRule
import org.testcontainers.containers.PostgreSQLContainer
import java.sql.DriverManager
import java.util.UUID
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TestPostgres : PostgreSQLContainer<TestPostgres>("postgres:16.11-alpine")

class PostgresStorageTest : StorageContract() {
    companion object {
        @ClassRule @JvmField val postgres = TestPostgres()
    }

    override fun newConfig(): DatabaseConfig {
        val schema = "test_" + UUID.randomUUID().toString().replace("-", "")
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
            connection.createStatement().use { it.execute("CREATE SCHEMA $schema") }
        }
        val separator = if ('?' in postgres.jdbcUrl) '&' else '?'
        return DatabaseConfig(
            postgres.jdbcUrl + separator + "currentSchema=$schema", postgres.username, postgres.password,
            "org.postgresql.Driver"
        )
    }

    @Test fun `packaged jar migrates a fresh PostgreSQL schema`() {
        val config = newConfig()
        val output = File.createTempFile("karbitrage-migration-", ".log")
        var process: Process? = null
        try {
            process = ProcessBuilder(
                System.getProperty("java.home") + "/bin/java", "-Denv=prod", "-cp",
                System.getProperty("karbitrage.testJar"), "com.artaxer.persistence.DatabaseSetupMainKt"
            ).apply {
                environment()["DATABASE_URL"] = config.url
                environment()["DATABASE_DRIVER"] = config.driver
                environment()["DATABASE_USER"] = config.user
                environment()["DATABASE_PASSWORD"] = config.password
                redirectErrorStream(true)
                redirectOutput(output)
            }.start()
            assertTrue(process.waitFor(30, TimeUnit.SECONDS), "Packaged migration timed out")
            assertEquals(0, process.exitValue(), output.readText())
            DriverManager.getConnection(config.url, config.user, config.password).use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery("SELECT COUNT(*) FROM book_snapshot").use { rows ->
                        assertTrue(rows.next()); assertEquals(0, rows.getInt(1))
                    }
                }
            }
        } finally {
            process?.destroyForcibly()
            output.delete()
        }
    }
}
