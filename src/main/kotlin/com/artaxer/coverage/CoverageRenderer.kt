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
            val halted = es.count { it.book.trading == false && it.book.error == null }
            val depth = es.count { it.book.depthError != null }
            val parts = mutableListOf("$usable/${es.size} usable")
            if (err > 0) parts.add("$err error(s)")
            if (halted > 0) parts.add("$halted halted")
            if (depth > 0) parts.add("$depth depth-failed")
            appendLine("  $ex: " + parts.joinToString(", "))
            es.firstOrNull { it.book.error != null }?.let { appendLine("      error: ${it.book.error}") }
        }
        appendLine()
        val s = report.summary
        appendLine(
            "Summary: ${s.present}/${s.expected} usable — ${s.missing} missing, ${s.halted} halted, " +
                    "${s.depthFailures} depth-failed, ${s.errors} errors"
        )
        appendLine("Gaps (${s.gaps.size}):")
        if (s.gaps.isEmpty()) {
            appendLine("  none")
        } else {
            s.gaps.forEach { appendLine("  - $it") }
        }
    }
}
