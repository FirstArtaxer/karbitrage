package com.artaxer.coverage

import kotlinx.serialization.json.Json

object CoverageRenderer {
    private val pretty = Json { prettyPrint = true; encodeDefaults = true; ignoreUnknownKeys = true }

    fun toJson(report: CoverageReport): String =
        pretty.encodeToString(CoverageReport.serializer(), report)

    /** Compact, human-readable summary for terminals and CI logs. */
    fun toTable(report: CoverageReport): String = buildString {
        appendLine("Karbitrage coverage report — ${report.generatedAt}")
        appendLine(
            "Venues: ${report.exchanges.joinToString(", ")}   " +
                    "Coins: ${report.coins.size}   Depth: ${if (report.includeDepth) "on" else "off"}"
        )
        appendLine()
        for (ex in report.exchanges) {
            val es = report.entries.filter { it.exchange == ex }
            val usable = es.count { it.book.usable }
            val err = es.count { it.book.error != null }
            appendLine("  $ex: $usable/${es.size} usable, $err error(s)")
            es.firstOrNull { it.book.error != null }?.let {
                appendLine("      error: ${it.book.error}")
            }
        }
        appendLine()
        appendLine("Gaps (${report.summary.gaps.size}):")
        if (report.summary.gaps.isEmpty()) {
            appendLine("  none")
        } else {
            report.summary.gaps.forEach { appendLine("  - $it") }
        }
        appendLine()
        appendLine(
            "Summary: ${report.summary.present}/${report.summary.expected} present, " +
                    "${report.summary.missing} missing, ${report.summary.errors} errors"
        )
    }
}
