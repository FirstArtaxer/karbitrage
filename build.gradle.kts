val kotlin_version: String by project
val logback_version: String by project
val exposed_version: String by project
val h2_version: String by project
val postgres_version: String by project
val ktor_version: String by project
val arrow_version: String by project

plugins {
    kotlin("jvm") version "2.0.0"
    id("io.ktor.plugin") version "2.3.11"
    id("org.jetbrains.kotlin.plugin.serialization") version "2.0.0"
}

group = "com.artaxer"
version = "0.0.1"

kotlin { jvmToolchain(17) }

tasks.withType<com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar>().configureEach {
    mergeServiceFiles()
    filesMatching("META-INF/services/**") { duplicatesStrategy = DuplicatesStrategy.INCLUDE }
}

// Tests always run against the embedded test configuration, regardless of the ambient
// -Denv / ENV of the machine running the build.
tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    systemProperty("env", "test")
}

// Exchange coverage probe (day-1 gate-0). Run live from the VPS: ./gradlew coverageProbe
tasks.register<JavaExec>("coverageProbe") {
    group = "application"
    description = "Probe the required exchanges and emit the market-coverage matrix as JSON"
    classpath = sourceSets.named("main").get().runtimeClasspath
    mainClass.set("com.artaxer.coverage.CoverageProbeMainKt")
}

application {
    mainClass.set("com.artaxer.ApplicationKt")

    val isDevelopment: Boolean = project.ext.has("development")
    applicationDefaultJvmArgs = listOf("-Dio.ktor.development=$isDevelopment")
}

repositories {
    mavenCentral()
}

// PostgreSQL checks are explicit and fail if Docker is unavailable; they never silently skip.
tasks.test {
    exclude("**/PostgresStorageTest*")
}
tasks.register<Test>("postgresTest") {
    group = "verification"
    description = "Run migration and repository integration tests against real PostgreSQL (Docker required)"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    include("**/PostgresStorageTest*")
    val jar = tasks.named<com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar>("shadowJar")
    dependsOn(jar)
    systemProperty("karbitrage.testJar", jar.get().archiveFile.get().asFile.absolutePath)
    shouldRunAfter(tasks.test)
}

dependencies {
    implementation("com.zaxxer:HikariCP:7.0.2")
    implementation("org.flywaydb:flyway-core:11.20.2")
    implementation("org.flywaydb:flyway-database-postgresql:11.20.2")
    implementation("io.arrow-kt:arrow-core:$arrow_version")
    implementation("io.arrow-kt:arrow-fx-coroutines:$arrow_version")
    implementation("io.arrow-kt:arrow-resilience:$arrow_version")
    implementation("io.ktor:ktor-server-rate-limit:$ktor_version")
    implementation("io.insert-koin:koin-ktor:3.5.6")
    testImplementation("io.insert-koin:koin-test:3.5.6")
    implementation("io.ktor:ktor-server-status-pages:$ktor_version")
    implementation("io.ktor:ktor-server-cors:$ktor_version")
    implementation("io.ktor:ktor-server-core-jvm")
    implementation("io.ktor:ktor-server-content-negotiation-jvm")
    implementation("io.ktor:ktor-serialization-kotlinx-json-jvm")
    implementation("org.jetbrains.exposed:exposed-core:$exposed_version")
    implementation("org.jetbrains.exposed:exposed-jdbc:$exposed_version")
    implementation("org.jetbrains.exposed:exposed-kotlin-datetime:$exposed_version")
    implementation("io.ktor:ktor-client-content-negotiation:$ktor_version")
    implementation("io.ktor:ktor-client-encoding:$ktor_version")
    implementation("com.h2database:h2:$h2_version")
    implementation("org.postgresql:postgresql:$postgres_version")
    implementation("io.ktor:ktor-server-netty-jvm")
    implementation("ch.qos.logback:logback-classic:$logback_version")
    implementation("io.ktor:ktor-client-core:$ktor_version")
    implementation("io.ktor:ktor-client-cio:$ktor_version")
    implementation("com.github.ben-manes.caffeine:caffeine:3.1.8")
    testImplementation("io.ktor:ktor-server-tests-jvm")
    testImplementation("org.jetbrains.kotlin:kotlin-test-junit:$kotlin_version")
    testImplementation("io.mockk:mockk:1.13.11")
    testImplementation("io.ktor:ktor-client-mock:$ktor_version")
    testImplementation("org.testcontainers:postgresql:1.21.4")
}

// Explicit invocation only; never part of tests, startup or CI.
tasks.register<JavaExec>("depthSmoke") {
    group = "application"
    description = "Read-only official depth smoke check for all 87 required books using certified configuration"
    classpath = sourceSets.named("main").get().runtimeClasspath
    mainClass.set("com.artaxer.exchange.DepthSmokeMainKt")
}
