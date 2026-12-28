package com.artaxer

import com.artaxer.route.configureExceptions
import com.artaxer.route.configureRouting
import com.artaxer.persistence.DatabaseRuntime
import com.artaxer.service.CryptoService
import com.artaxer.service.DataProviderService
import com.artaxer.service.PriceExtractor
import com.artaxer.service.PriceService
import com.artaxer.service.event.ExchangePriceEvent
import com.artaxer.service.event.EventDispatcher
import com.artaxer.service.exchange.NobitexExchange
import com.typesafe.config.ConfigFactory
import io.github.classgraph.ClassGraph
import io.github.classgraph.ClassInfoList
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.config.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.plugins.cors.routing.*
import io.ktor.server.plugins.ratelimit.*
import io.ktor.server.request.path
import io.ktor.util.logging.*
import kotlinx.coroutines.asCoroutineDispatcher
import org.jetbrains.exposed.sql.Database
import org.koin.dsl.module
import org.koin.ktor.ext.inject
import org.koin.ktor.plugin.Koin
import java.util.concurrent.Executors
import kotlin.time.Duration.Companion.seconds


/**
 * Raised for unusable configuration. It carries a single, actionable message so that a
 * misconfigured deployment fails at startup with a readable reason instead of a bare NPE.
 */
class ConfigurationException(message: String) : RuntimeException(message)

data class DatabaseConfig(
    val url: String,
    val user: String,
    val password: String,
    val driver: String,
    val maximumPoolSize: Int = 5
) {
    init { require(maximumPoolSize in 1..20) { "Database pool must have 1–20 connections" } }
}

object AppConfig {
    /**
     * Used when neither `-Denv=` nor `ENV` is provided, so that `./gradlew run` and
     * `java -jar karbitrage-all.jar` work out of the box against an ephemeral database.
     */
    const val DEFAULT_ENVIRONMENT = "local"

    private val configFilesByEnvironment = linkedMapOf(
        "local" to "application-local.conf",
        "test" to "application-test.conf",
        "develop" to "application-dev.conf",
        "prod" to "application.conf"
    )

    val environment: String =
        System.getProperty("env") ?: System.getenv("ENV") ?: DEFAULT_ENVIRONMENT

    private val explicitlyConfigured =
        System.getProperty("env") != null || System.getenv("ENV") != null

    fun isDefaultEnvironment() = !explicitlyConfigured

    @Volatile
    private var resolved: DatabaseConfig? = null

    /** Database settings, loaded and validated once. */
    val database: DatabaseConfig
        get() = resolved ?: loadDatabaseConfig().also { resolved = it }

    private fun loadDatabaseConfig(): DatabaseConfig {
        val fileName = configFilesByEnvironment[environment] ?: throw ConfigurationException(
            "Unknown environment '$environment'. Supported environments: " +
                    "${configFilesByEnvironment.keys.sorted()}. Set it with -Denv=<name> or ENV=<name>."
        )

        val config = try {
            HoconApplicationConfig(ConfigFactory.load(fileName))
        } catch (e: Exception) {
            throw ConfigurationException(
                "Cannot load '$fileName' for environment '$environment': ${e.message}"
            )
        }

        val missing = mutableListOf<String>()
        /**
         * Reads a mandatory configuration value. [allowEmpty] accepts a defined-but-blank value,
         * which is legitimate for credentials (embedded databases use an empty password).
         */
        fun value(path: String, allowEmpty: Boolean = false): String {
            val raw = try {
                config.tryGetString(path)
            } catch (e: Exception) {
                null
            }
            val unusable = raw == null || (raw.isBlank() && !allowEmpty)
            return if (unusable) {
                missing += path
                ""
            } else {
                raw
            }
        }

        val databaseConfig = DatabaseConfig(
            url = value("ktor.database.url"),
            user = value("ktor.database.user"),
            password = value("ktor.database.password", allowEmpty = true),
            driver = value("ktor.database.driver")
        )

        if (missing.isNotEmpty()) {
            throw ConfigurationException(
                "Missing database configuration in '$fileName' (environment '$environment'): " +
                        "${missing.joinToString(", ")}. In production these are provided through the " +
                        "DATABASE_URL, DATABASE_USER, DATABASE_PASSWORD and DATABASE_DRIVER environment variables."
            )
        }
        return databaseConfig
    }
}

/**
 * One bounded pool for the application. Migrations complete before any handle is returned.
 */
object AppDatabase {
    @Volatile private var runtime: DatabaseRuntime? = null
    private fun current(): DatabaseRuntime = runtime ?: synchronized(this) {
        runtime ?: DatabaseRuntime.open(AppConfig.database).also { runtime = it }
    }
    val instance: Database get() = current().database
    val dataSource get() = current().dataSource
    fun close() = synchronized(this) { runtime?.close(); runtime = null }
}

fun getDatabase(): Database = AppDatabase.instance


fun main() {
    embeddedServer(Netty, port = 8080, host = "0.0.0.0", module = Application::module)
        .start(wait = true)
}

fun Application.module() {
    logStartupConfiguration()
    // Fail fast on an unusable configuration instead of failing on the first database access.
    AppConfig.database
    AppDatabase.instance
    environment.monitor.subscribe(ApplicationStopped) { AppDatabase.close() }
    configureKoin()
    configureSerialization()
    configureRouting()
    configureExceptions()
    rateLimit()
    if (AppConfig.environment != "test") initDataProvider()
}

private val startupLogger = KtorSimpleLogger("com.artaxer.Application")

private fun Application.logStartupConfiguration() {
    startupLogger.info("Starting karbitrage with environment '${AppConfig.environment}'.")
    if (AppConfig.isDefaultEnvironment()) {
        startupLogger.warn(
            "No environment given (-Denv=... or ENV=...). Falling back to '${AppConfig.DEFAULT_ENVIRONMENT}' " +
                    "which uses an in-memory database: data is not persisted. " +
                    "Use -Denv=prod (or ENV=prod) for a real deployment."
        )
    }
}

/**
 * Endpoints that monitoring hits continuously. They must never be throttled: a 429 here makes
 * monitoring mark a perfectly healthy instance as unhealthy.
 */
private val healthProbePaths = setOf("/health", "/ready")

private enum class TrafficClass { HealthProbe, Api }

private fun ApplicationCall.trafficClass(): TrafficClass =
    if (request.path() in healthProbePaths) TrafficClass.HealthProbe else TrafficClass.Api

fun Application.rateLimit() {
    install(RateLimit) {
        global {
            // Probe traffic and ordinary traffic are bucketed separately, so exhausting the API
            // budget can never spill over onto the probes.
            requestKey { call -> call.trafficClass() }
            rateLimiter { call, _ ->
                when (call.trafficClass()) {
                    TrafficClass.HealthProbe -> RateLimiter.Unlimited
                    TrafficClass.Api -> RateLimiter.default(limit = 50, refillPeriod = 60.seconds)
                }
            }
        }
    }
}

val koinModule = module {
    single { CryptoService() }
    single { PriceService() }
    single {
        // The single CryptoService instance is shared by the read path (routes) and the
        // write path (event handling), so only one schema bootstrap and one DI graph exist.
        EventDispatcher().apply {
            register(ExchangePriceEvent::class.java, get<CryptoService>())
        }
    }
    single { DataProviderService(get()) }
    single { NobitexExchange() }
}

fun Application.initDataProvider() {
    val dataProviderService: DataProviderService by inject()
    dataProviderService.fetchAndSaveData()
}

fun Application.configureSerialization() {
    install(ContentNegotiation) {
        json()
    }
    install(CORS) {
        anyHost()
    }
}
fun Application.configureKoin() {
    install(Koin) {
        modules(koinModule)
    }
}

val context = Executors.newFixedThreadPool(50).asCoroutineDispatcher()
object ReflectionHelper {
    private val graphData =
        ClassGraph().enableAllInfo().acceptPackages("com.artaxer.service.exchange").scan()
    val exchanges: ClassInfoList =
        graphData.allClasses.filter { it.superclass?.name?.endsWith(PriceExtractor::class.java.simpleName) ?: false }
}
