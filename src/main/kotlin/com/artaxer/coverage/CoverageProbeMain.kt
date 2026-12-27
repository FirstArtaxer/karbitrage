package com.artaxer.coverage

import io.ktor.client.*
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.Clock
import java.io.File
import kotlin.system.exitProcess

private fun defaultProbers(client: HttpClient): List<VenueProber> = listOf(
    NobitexProber(client),
    WallexProber(client),
    TabdealProber(client),
    LBankProber(client, System.getenv("L_BANK_API_KEY"), System.getenv("L_BANK_SECRET"))
)

/**
 * CLI entry point: `./gradlew coverageProbe --args="--json out.json"`.
 *
 * Flags:
 *   --json <path>      also write the JSON report to <path>
 *   --no-depth         skip per-market depth fetches (metadata only)
 *   --coin <CANONICAL> restrict to one coin
 *   --venue <name>     restrict to one venue (e.g. --venue LBank)
 *
 * Exit code 0 only when every required market is present with no errors; otherwise 1. A live run
 * is meant to be executed from the VPS (or wherever the production instance runs).
 */
fun main(args: Array<String>) {
    val argValue: (String) -> String? = { flag ->
        val i = args.indexOf(flag)
        if (i >= 0) args.getOrNull(i + 1) else null
    }
    val jsonFile = argValue("--json")
    val includeDepth = !args.contains("--no-depth")
    val coinFilter = argValue("--coin")?.uppercase()
    val venueFilter = argValue("--venue")

    val client = defaultHttpClient()
    val probers = defaultProbers(client).filter { venueFilter == null || it.exchange.equals(venueFilter, true) }
    val coins = LAUNCH_COINS.filter {
        coinFilter == null || it.canonical.equals(coinFilter, true) || it.aliases.any { a -> a.equals(coinFilter, true) }
    }
    if (probers.isEmpty() || coins.isEmpty()) {
        System.err.println("No venues or coins selected after filters; nothing to do.")
        client.close()
        exitProcess(2)
    }

    val probe = CoverageProbe(probers, coins, source = "cli")
    val report = runBlocking { probe.run(includeDepth = includeDepth, now = Clock.System.now()) }

    val json = CoverageRenderer.toJson(report)
    println(json)
    jsonFile?.let { File(it).writeText(json) }
    CoverageRenderer.toTable(report).lineSequence().forEach { System.err.println(it) }

    val exitCode = if (report.summary.missing == 0 && report.summary.errors == 0) 0 else 1
    client.close()
    exitProcess(exitCode)
}
