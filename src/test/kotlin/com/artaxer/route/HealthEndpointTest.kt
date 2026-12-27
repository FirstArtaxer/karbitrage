package com.artaxer.route

import com.artaxer.koinModule
import com.artaxer.module
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.server.testing.*
import org.junit.After
import org.junit.Before
import org.koin.core.context.GlobalContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The health probes are polled continuously by monitoring. If they ever shared the budget of
 * ordinary traffic, a burst of API calls would make /health and /ready answer 429 and monitoring
 * would mark a healthy instance as unhealthy.
 */
class HealthEndpointTest {

    private companion object {
        /** The global limiter allows 50 requests per minute; go clearly past it. */
        const val REQUEST_COUNT = 75
    }

    @Before
    fun before() {
        GlobalContext.startKoin {
            modules(koinModule)
        }
    }

    @After
    fun after() {
        GlobalContext.stopKoin()
    }

    @Test
    fun `health probes are never throttled by the rate limiter`() = testApplication {
        application {
            module()
        }

        repeat(REQUEST_COUNT) { index ->
            assertEquals(
                HttpStatusCode.OK,
                client.get("health").status,
                "health probe was throttled after $index successful calls"
            )
        }
        assertEquals(HttpStatusCode.OK, client.get("ready").status, "readiness probe was throttled")
    }

    @Test
    fun `ordinary traffic is still rate limited`() = testApplication {
        application {
            module()
        }

        val statuses = (1..REQUEST_COUNT).map { client.get("symbols").status }

        assertTrue(
            statuses.contains(HttpStatusCode.TooManyRequests),
            "expected ordinary traffic to be rate limited within $REQUEST_COUNT requests"
        )
    }
}
