package com.artaxer.persistence

import com.artaxer.DatabaseConfig
import java.util.UUID

class H2StorageTest : StorageContract() {
    override fun newConfig() = DatabaseConfig(
        "jdbc:h2:mem:storage_${UUID.randomUUID()}", "sa", "", "org.h2.Driver"
    )
}
