package com.artaxer.persistence

import com.artaxer.AppConfig

/** Apply migrations without starting HTTP or exchange collection. Uses the normal environment configuration. */
fun main() {
    DatabaseRuntime.open(AppConfig.database).use { }
}
