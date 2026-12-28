package com.artaxer.market

import kotlinx.datetime.Instant
import kotlinx.serialization.json.Json
import java.util.UUID
import kotlin.test.*

class MarketModelsTest {
    @Test fun `decimals serialize as exact strings and compare independent of scale`() {
        val amount = Decimal.parse("12345678901234567890.123456789012345678")
        val encoded = Json.encodeToString(Money.serializer(), Money(amount, Currency.TOMAN))
        assertTrue(encoded.contains("\"12345678901234567890.123456789012345678\""))
        assertEquals(Money(amount, Currency.TOMAN), Json.decodeFromString(Money.serializer(), encoded))
        assertEquals(Decimal.parse("1.00"), Decimal.parse("1"))
    }

    @Test fun `out of storage precision and nonfinite inputs are rejected without rounding`() {
        for (input in listOf("0.0000000000000000001", "100000000000000000000", "1E+2147483647", "NaN", "Infinity")) {
            assertFailsWith<IllegalArgumentException>(input) { Decimal.parse(input) }
        }
    }

    @Test fun `rial conversion uses ten rials per toman and cannot mix USDT`() {
        assertEquals(Money(Decimal.parse("123.45"), Currency.TOMAN), PriceUnit.IRR.normalize(Decimal.parse("1234.5")))
        assertEquals(Money(Decimal.parse("1234.5"), Currency.TOMAN), PriceUnit.TOMAN.normalize(Decimal.parse("1234.5")))
        assertEquals(Money(Decimal.parse("1.5"), Currency.USDT), PriceUnit.USDT.normalize(Decimal.parse("1.5")))
    }

    @Test fun `books reject empty unsorted crossed and nonpositive levels`() {
        fun level(price: String) = BookLevel(Decimal.parse(price), Decimal.parse("1"))
        fun book(bids: List<BookLevel>, asks: List<BookLevel>) = BookSnapshot(
            UUID.randomUUID(), UUID.randomUUID(), "fixture", null,
            Instant.parse("2026-12-28T00:00:00Z"), bids, asks
        )
        assertFailsWith<IllegalArgumentException> { book(emptyList(), listOf(level("101"))) }
        assertFailsWith<IllegalArgumentException> { book(listOf(level("99"), level("100")), listOf(level("101"))) }
        assertFailsWith<IllegalArgumentException> { book(listOf(level("102")), listOf(level("101"))) }
        assertFailsWith<IllegalArgumentException> { BookLevel(Decimal.parse("1"), Decimal.parse("0")) }
        assertFailsWith<IllegalArgumentException> { level("0") }
    }

    @Test fun `audit costs preserve signed net profit`() {
        val costs = CalculationCosts(
            Decimal.parse("6000000"), Decimal.parse("6100000"), Decimal.parse("12000"),
            Decimal.parse("12200"), Decimal.parse("0"), Decimal.parse("10000")
        )
        assertEquals(Decimal.parse("65800"), costs.netProfit())
        assertEquals(Decimal.parse("-34200"), costs.copy(sellProceeds = Decimal.parse("6000000")).netProfit())
    }

    @Test fun `history pages enforce finite limits and valid cursors`() {
        assertFailsWith<IllegalArgumentException> { HistoryPage(limit = 0) }
        assertFailsWith<IllegalArgumentException> { HistoryPage(limit = 501) }
        assertFailsWith<IllegalArgumentException> { HistoryPage(beforeId = -1) }
    }
}
