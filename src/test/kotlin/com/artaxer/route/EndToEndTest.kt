package com.artaxer.route

import com.artaxer.koinModule
import com.artaxer.module
import com.artaxer.service.CryptoCode
import com.artaxer.service.CryptoDto
import com.artaxer.service.event.ExchangePriceEvent
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.coroutines.delay
import kotlinx.datetime.toKotlinLocalDateTime
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Before
import org.koin.core.context.GlobalContext
import java.time.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class EndToEndTest {
    @Before
    fun before() {
        // Start Koin with the module(s) needed for your tests
        GlobalContext.startKoin {
            modules(koinModule)
        }
    }

    @After
    fun after() {
        // Stop Koin after each test
        GlobalContext.stopKoin()
    }

    @Test
    fun `symbols test`() = testApplication {
        application {
            module()
        }
        client.get("symbols").apply {
            assertEquals(HttpStatusCode.OK, status)
            assertEquals(Json.encodeToString(CryptoCode.entries.map { it.name }), bodyAsText())
        }
    }

    @Test
    fun `exchange endpoint exposes only the launch allowlist`() = testApplication {
        application { module() }
        val response = client.get("exchanges")
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(listOf("NOBITEX", "WALLEX", "TABDEAL", "LBANK"),
            Json.decodeFromString<List<String>>(response.bodyAsText()))
    }

    @Test
    fun `last prices test`() = testApplication {
        application {
            module()
        }
        val priceEvent = ExchangePriceEvent(
            name = "ex1",
            prices = mapOf("BTC" to 50000.0),
            dateTime = LocalDateTime.of(2024, 7, 7, 12, 12).toKotlinLocalDateTime()
        )
        priceEvent.publish()
        delay(500)
        client.get("cryptos/last-prices").apply {
            assertEquals(HttpStatusCode.OK, status)
            assertEquals(
                """[{"symbol":"BTC","price":50000.0,"exchange":"ex1","dateTime":"2024-07-07T12:12"}]""",
                bodyAsText()
            )
        }
    }

    @Test
    fun `history rejects invalid bounds and malformed parameters`() = testApplication {
        application { module() }
        val query = "/cryptos/prices?symbol=BTC&from=2026-12-01T00:00&to=2026-12-02T00:00"
        for (url in listOf(
            "$query&limit=0", "$query&limit=501", "$query&limit=abc",
            "$query&before=-1", "$query&before=abc", "$query&withMargins=maybe",
            "/cryptos/prices?symbol=BTC&from=invalid&to=2026-12-02T00:00",
            "/cryptos/prices?symbol=BTC&from=2026-12-03T00:00&to=2026-12-02T00:00",
            "/cryptos/prices?symbol=BTC&from=2026-10-01T00:00&to=2026-12-02T00:00"
        )) {
            assertEquals(HttpStatusCode.BadRequest, client.get(url).status, url)
        }
    }

    @Test
    fun `history exposes a next cursor and filters exact symbols`() = testApplication {
        application { module() }
        startApplication()
        repeat(3) { index ->
            ExchangePriceEvent("history", mapOf("BTC" to (10.0 + index), "BTCX" to 999.0),
                LocalDateTime.of(2026, 12, 28, 12, 0).toKotlinLocalDateTime()).publish()
        }
        val url = "/cryptos/prices?symbol=BTC&from=2026-12-28T00:00&to=2026-12-29T00:00&limit=2"
        val first = client.get(url)
        assertEquals(HttpStatusCode.OK, first.status)
        assertEquals(listOf(12.0, 11.0), Json.decodeFromString<List<CryptoDto>>(first.bodyAsText()).map { it.price })
        val cursor = assertNotNull(first.headers["X-Next-Cursor"])
        val second = client.get("$url&before=$cursor")
        assertEquals(listOf(10.0), Json.decodeFromString<List<CryptoDto>>(second.bodyAsText()).map { it.price })
        assertEquals(null, second.headers["X-Next-Cursor"])
    }
}
