package com.artaxer.exchange

import com.artaxer.market.*
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.io.File
import java.util.UUID
import kotlin.system.exitProcess

/** Opt-in read-only VPS check. No implicit fees, units, asset aliases or trading rules. */
fun main(args: Array<String>) = runBlocking {
    require(args.size == 2 && args[0] == "--config") { "Usage: depthSmoke --config <certified-markets.json>" }
    val config = Json.parseToJsonElement(File(args[1]).readText()).jsonArray
    val version = UUID.randomUUID()
    val definitions = config.map { element ->
        val o = element.jsonObject
        fun text(key: String) = o[key]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: error("Missing configuration field $key")
        fun decimal(key: String) = Decimal.parse(text(key))
        val definition = MarketDefinition(UUID.randomUUID(), version, ExchangeAdapters.parse(text("exchange")),
            Asset.valueOf(text("base")), Currency.valueOf(text("quote")), text("nativeSymbol"), PriceUnit.valueOf(text("sourceUnit")),
            MarketRules(decimal("quantityStep"), decimal("priceTick"), decimal("minimumQuantity"),
                decimal("minimumNotional"), decimal("takerFeeRate")))
        definition to text("certifiedNativeBase")
    }
    require(definitions.map { RequiredBook(it.first.exchange, it.first.base, it.first.quote) }.distinct().size == definitions.size) { "Duplicate configured markets" }
    require(definitions.all { RequiredBook(it.first.exchange, it.first.base, it.first.quote) in LaunchMarkets.required }) { "Configuration outside launch matrix" }
    val results = mutableListOf<JsonObject>()
    HttpClient(CIO) {
        install(HttpTimeout) { requestTimeoutMillis = 10_000; connectTimeoutMillis = 3_000; socketTimeoutMillis = 5_000 }
    }.use { client ->
        for (venue in ExchangeAdapters.enabled) {
            val aliases = definitions.filter { it.first.exchange == venue }.map { it.second to it.first.base }
            require(aliases.groupBy { it.first }.values.all { entries -> entries.map { it.second }.distinct().size == 1 }) { "Conflicting certified aliases" }
            val adapter = ExchangeAdapters.create(venue, client, certifiedAliases = aliases.toMap())
            var metadataError: String? = null
            val metadata = try { adapter.markets() } catch (e: Exception) {
                if (e is CancellationException) throw e
                metadataError = e.message ?: e.javaClass.simpleName
                emptyList()
            }
            for (required in LaunchMarkets.required.filter { it.exchange == venue }) {
                val configured = definitions.singleOrNull { it.first.exchange == venue && it.first.base == required.base && it.first.quote == required.quote }
                var status = "gap"
                var detail: String
                var sourceReference: String? = null
                var trading: Boolean? = null
                try {
                    check(metadataError == null) { "metadata: $metadataError" }
                    check(configured != null) { "missing certified configuration" }
                    val native = metadata.singleOrNull { it.nativeSymbol == configured.first.nativeSymbol }
                    check(native != null) { "configured native market not listed" }
                    check(native.baseToken == configured.second) { "certified native base differs" }
                    trading = native.trading
                    // Conservative serial pacing for this manual connectivity check only.
                    delay(1_000)
                    val snapshot = adapter.snapshot(configured.first, native)
                    sourceReference = snapshot.sourceReference
                    if (trading == true) { status = "ok"; detail = "two-sided normalized depth" }
                    else detail = "depth observed; trading state not certified by metadata"
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    detail = e.message ?: e.javaClass.simpleName
                }
                val result = buildJsonObject {
                    put("exchange", venue.name); put("base", required.base.name); put("quote", required.quote.name)
                    put("nativeSymbol", configured?.first?.nativeSymbol); put("status", status); put("detail", detail)
                    put("trading", trading?.let(::JsonPrimitive) ?: JsonNull)
                    put("sourceReference", sourceReference)
                }
                results += result
                println(result)
            }
        }
    }
    val gaps = results.count { it["status"]!!.jsonPrimitive.content != "ok" }
    System.err.println("${results.size} required books checked; $gaps release-blocking gaps")
    if (gaps > 0) exitProcess(1)
}
