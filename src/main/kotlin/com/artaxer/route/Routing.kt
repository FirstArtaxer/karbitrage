package com.artaxer.route

import com.artaxer.AppConfig
import com.artaxer.AppDatabase
import com.artaxer.ReflectionHelper
import com.artaxer.service.*
import com.github.benmanes.caffeine.cache.Cache
import com.github.benmanes.caffeine.cache.Caffeine
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.plugins.statuspages.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.utils.io.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.sql.transactions.transaction
import org.koin.ktor.ext.inject
import java.time.Duration

fun Application.configureRouting() {
    val jsonSerializer = Json
    val cryptoService: CryptoService by inject()
    routing {
        /**
         * Liveness probe: the process is up and serving. It never touches external dependencies.
         */
        get("health") {
            call.respond(
                HttpStatusCode.OK,
                mapOf(
                    "status" to "UP",
                    "environment" to AppConfig.environment
                )
            )
        }

        /**
         * Readiness probe: the process is up *and* its database answers queries.
         */
        get("ready") {
            val databaseReachable = runCatching {
                withContext(Dispatchers.IO) {
                    transaction(AppDatabase.instance) { exec("SELECT 1") {} }
                }
            }.isSuccess

            if (databaseReachable) {
                call.respond(HttpStatusCode.OK, mapOf("status" to "UP", "database" to "UP"))
            } else {
                call.respond(
                    HttpStatusCode.ServiceUnavailable,
                    mapOf("status" to "DOWN", "database" to "unreachable")
                )
            }
        }

        /**
         * this route emit prices via sse method
         */
        get("cryptos/prices/live") {
            val symbol = call.parameters["symbol"]
            call.response.cacheControl(CacheControl.NoCache(null))
            call.respondBytesWriter(contentType = ContentType.Text.EventStream) {
                PriceBroker.priceFlow.collect { cryptoDto ->
                    if (symbol != null && cryptoDto.symbol != symbol) {
                        return@collect
                    }
                    writeStringUtf8(jsonSerializer.encodeToString(cryptoDto))
                    writeStringUtf8("\n")
                    flush()
                }
            }
        }
        get("cryptos/prices") {
            val fromDateTime =
                call.parameters["from"]?.toLocalDateTime() ?: throwBadRequestEx("from parameter should be filled")
            val toDateTime =
                call.parameters["to"]?.toLocalDateTime() ?: throwBadRequestEx("to parameter should be filled")
            val symbol = call.parameters["symbol"] ?: throwBadRequestEx("symbol parameter should be filled")
            val withMargins = call.parameters["withMargins"]
            val cacheKey = "$symbol-$fromDateTime-$toDateTime"
            val cachedPrices = pricesCache.getIfPresent(cacheKey)
            val prices = if (cachedPrices == null) {
                val dbPrices = cryptoService.getPricesHistory(
                    fromDateTime = fromDateTime,
                    toDateTime = toDateTime,
                    symbol = symbol
                )
                pricesCache.put(cacheKey, dbPrices)
                dbPrices
            } else
                cachedPrices

            val result = withMargins?.let { prices.addCryptoMarginDto() } ?: prices
            call.respond(HttpStatusCode.OK, result)
        }
        get("cryptos/last-prices") {
            val cachedLatestPrices = pricesCache.getIfPresent("latestPrices")
            val latestPrices = if (cachedLatestPrices == null) {
                val dbPrices = cryptoService.getLatestPrices()
                pricesCache.put("latestPrices", dbPrices)
                dbPrices
            } else
                cachedLatestPrices
            call.respond(HttpStatusCode.OK, latestPrices)
        }
        get("symbols") {
            call.respond(HttpStatusCode.OK, CryptoCode.entries.map { it.name })
        }
        get("exchanges") {
            call.respond(HttpStatusCode.OK, ReflectionHelper.exchanges.map { it.simpleName })
        }
    }
}
fun Application.configureExceptions() {
    install(StatusPages) {
        exception<BadRequestException> { call, throwable ->
            call.respond(
                HttpStatusCode.BadRequest,
                ExceptionResponse(throwable.message ?: "bad request")
            )
        }

        exception<NotFoundException> { call, throwable ->
            call.respond(
                HttpStatusCode.NotFound,
                ExceptionResponse(throwable.message ?: "resource not found")
            )
        }

        // Catch-all: log the real cause server-side, return a stable 500 to the client.
        exception<Throwable> { call, throwable ->
            call.application.log.error("Unhandled error while handling ${call.request.local.uri}", throwable)
            call.respond(
                HttpStatusCode.InternalServerError,
                ExceptionResponse("unexpected server error")
            )
        }
    }
}

@Serializable
data class ExceptionResponse(
    val message: String
)

class BadRequestException(override val message: String) : Throwable()
class NotFoundException(override val message: String) : Throwable()

fun throwBadRequestEx(message: String): Nothing = throw BadRequestException(message)
fun throwNotFoundEx(message: String): Nothing = throw NotFoundException(message)
private val pricesCache: Cache<String, List<CryptoDto>> = Caffeine.newBuilder()
    .expireAfterWrite(Duration.ofMinutes(1))
    .build()
