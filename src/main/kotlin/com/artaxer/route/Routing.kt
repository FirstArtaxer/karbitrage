package com.artaxer.route

import com.artaxer.AppConfig
import com.artaxer.AppDatabase
import com.artaxer.exchange.ExchangeAdapters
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
import kotlinx.datetime.toJavaLocalDateTime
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
                parseHistoryDate(call.parameters["from"], "from")
            val toDateTime =
                parseHistoryDate(call.parameters["to"], "to")
            val symbol = call.parameters["symbol"] ?: throwBadRequestEx("symbol parameter should be filled")
            if (!symbol.matches(Regex("[A-Za-z0-9]{1,32}"))) throwBadRequestEx("invalid symbol")
            if (fromDateTime > toDateTime || Duration.between(fromDateTime.toJavaLocalDateTime(), toDateTime.toJavaLocalDateTime()) > Duration.ofDays(31)) {
                throwBadRequestEx("history range must be ordered and at most 31 days")
            }
            val limit = call.parameters["limit"]?.let { it.toIntOrNull() ?: throwBadRequestEx("invalid limit") } ?: 100
            if (limit !in 1..500) throwBadRequestEx("limit must be between 1 and 500")
            val before = call.parameters["before"]?.let { it.toLongOrNull() ?: throwBadRequestEx("invalid cursor") }
            if (before != null && before <= 0) throwBadRequestEx("cursor must be positive")
            val withMargins = call.parameters["withMargins"]?.let {
                it.toBooleanStrictOrNull() ?: throwBadRequestEx("withMargins must be true or false")
            } ?: false
            val page = cryptoService.getPricesHistory(fromDateTime, toDateTime, symbol, limit, before)
            page.nextCursor?.let { call.response.headers.append("X-Next-Cursor", it.toString()) }
            val result = if (withMargins) page.prices.addCryptoMarginDto() else page.prices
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
            call.respond(HttpStatusCode.OK, ExchangeAdapters.enabled.map { it.name })
        }
    }
}

private fun parseHistoryDate(raw: String?, name: String): kotlinx.datetime.LocalDateTime {
    if (raw == null) throwBadRequestEx("$name parameter should be filled")
    return try { raw.toLocalDateTime() } catch (_: IllegalArgumentException) {
        throwBadRequestEx("invalid $name timestamp")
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
