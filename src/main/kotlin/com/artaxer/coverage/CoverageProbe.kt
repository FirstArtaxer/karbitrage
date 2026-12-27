package com.artaxer.coverage

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant

/**
 * Runs the coverage matrix: for each venue, for each quote it is expected to cover, for each launch
 * coin. Venue market tables are loaded concurrently so one unreachable venue is captured without
 * aborting the rest. This is a read-only discovery tool: it issues only the documented
 * market-metadata and (optionally) depth requests.
 */
class CoverageProbe(
    private val probers: List<VenueProber>,
    private val coins: List<CoinSpec>,
    private val source: String = "coverage-probe"
) {
    suspend fun run(
        includeDepth: Boolean = true,
        now: Instant = Clock.System.now()
    ): CoverageReport {
        val tables: List<Pair<VenueProber, VenueMarketTable>> = coroutineScope {
            probers.map { prober ->
                prober to async {
                    runCatching { prober.load() }.getOrElse { VenueMarketTable(error = classify(it)) }
                }
            }.map { (prober, job) -> prober to job.await() }
        }

        val entries = tables.flatMap { (prober, table) ->
            prober.expectedQuotes().flatMap { quote ->
                coins.map { coin ->
                    CoverageEntry(coin, prober.exchange, quote, prober.probe(table, coin, quote, now, includeDepth))
                }
            }
        }

        val summary = CoverageSummary(
            expected = entries.size,
            present = entries.count { it.book.usable },
            missing = entries.count { it.book.error == null && !it.book.present },
            halted = entries.count { it.book.error == null && it.book.present && it.book.trading == false },
            depthFailures = entries.count {
                it.book.error == null && it.book.present && it.book.trading != false && it.book.depthError != null
            },
            errors = entries.count { it.book.error != null },
            gaps = entries.filter { !it.book.usable }.map {
                val reason = when {
                    it.book.error != null -> it.book.error!!
                    !it.book.present -> it.book.note ?: "absent"
                    it.book.trading == false -> "halted"
                    it.book.depthError != null -> "depth: ${it.book.depthError}"
                    else -> "unknown"
                }
                "${it.coin.canonical}/${it.quote} @ ${it.exchange}: $reason"
            }
        )

        return CoverageReport(
            generatedAt = now,
            source = source,
            includeDepth = includeDepth,
            coins = coins,
            exchanges = probers.map { it.exchange },
            entries = entries,
            summary = summary
        )
    }
}
