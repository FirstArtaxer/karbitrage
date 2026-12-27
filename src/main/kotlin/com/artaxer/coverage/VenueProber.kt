package com.artaxer.coverage

import io.ktor.client.*
import io.ktor.client.engine.cio.*
import io.ktor.client.network.sockets.*
import io.ktor.client.plugins.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.datetime.Instant
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.*
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class HttpStatusException(val code: Int) : Exception("http_$code")

/** A venue returned HTTP 200 but an application-level error code (e.g. LBank code != 200). */
class ApiCodeException(val code: Int, val reason: String?) : Exception("code_$code: ${reason ?: "unknown"}")

/**
 * A single native market as advertised by a venue's market-metadata endpoint, already parsed into
 * a normalised shape. Prices/quantities stay as source strings.
 */
data class NativeMarket(
    val nativeSymbol: String,
    val base: String,
    val quoteToken: String,
    val quoteCurrency: QuoteCurrency,
    val sourceUnit: String?,
    val trading: Boolean? = null,
    val bestBid: String? = null,
    val bestAsk: String? = null,
    val bidLevels: Int? = null,
    val askLevels: Int? = null
)

/**
 * The parsed market-metadata table for one venue. A transport/parse failure is captured in
 * [error] with an empty [markets] list so one unreachable venue never aborts the run.
 */
data class VenueMarketTable(
    val error: String? = null,
    val markets: List<NativeMarket> = emptyList()
)

data class DepthResult(
    val bestBid: String?,
    val bestAsk: String?,
    val bidLevels: Int?,
    val askLevels: Int?
)

interface VenueProber {
    val exchange: String

    /** Quotes this venue is expected to cover (Iranian venues: TOMAN + USDT; LBank: USDT only). */
    fun expectedQuotes(): List<QuoteCurrency>

    /** Whether the venue exposes a per-market depth endpoint (for bid/ask + level counts). */
    val supportsDepth: Boolean

    /** Fetch and parse the venue market list. One network call; errors are captured, not thrown. */
    suspend fun load(): VenueMarketTable

    /**
     * Build the coverage book for one (coin, quote) from an already-loaded [table]. Fetches depth
     * when [depth] is true and metadata lacks positive bid/ask prices and nonempty level counts
     * on both sides. Empty or incomplete books are reported as depth failures.
     */
    suspend fun probe(
        table: VenueMarketTable,
        coin: CoinSpec,
        quote: QuoteCurrency,
        now: Instant,
        depth: Boolean
    ): MarketBook
}

/** Shared HTTP client: bounded deadlines, no automatic throw on an HTTP error status. */
fun defaultHttpClient(): HttpClient = HttpClient(CIO) {
    expectSuccess = false
    install(HttpTimeout) {
        connectTimeoutMillis = 8_000
        socketTimeoutMillis = 10_000
        requestTimeoutMillis = 12_000
    }
    defaultRequest {
        header(HttpHeaders.Accept, "application/json")
    }
}

val coverageJson = Json { ignoreUnknownKeys = true }

/** Classify a failure into a short, gate-relevant label. */
fun classify(e: Throwable): String = when (e) {
    is ConnectTimeoutException -> "connect_timeout"
    is SocketTimeoutException -> "socket_timeout"
    is UnknownHostException -> "unreachable"
    is HttpStatusException -> "http_${e.code}"
    is ApiCodeException -> "code_${e.code}"
    is SerializationException -> "parse_error"
    else -> e::class.java.simpleName.removeSuffix("Exception").lowercase()
}

/** Throw unless the status is 2xx, so error responses are classified like any other failure. */
fun ensureStatus(response: HttpResponse) {
    if (response.status.value !in 200..299) throw HttpStatusException(response.status.value)
}

/** String content of a JSON primitive (works for quoted and numeric values); null otherwise. */
fun JsonElement?.str(name: String): String? =
    (this as? JsonObject)?.get(name)?.let { if (it is JsonPrimitive) it.content else null }

fun JsonElement?.intField(name: String): Int? =
    (this as? JsonObject)?.get(name)?.let { if (it is JsonPrimitive) it.intOrNull else null }

fun JsonElement?.boolField(name: String): Boolean? =
    (this as? JsonObject)?.get(name)?.let { if (it is JsonPrimitive) it.booleanOrNull else null }
