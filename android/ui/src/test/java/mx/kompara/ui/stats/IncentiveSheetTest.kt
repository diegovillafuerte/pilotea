package mx.kompara.ui.stats

import org.junit.Assert.*
import org.junit.Test
import java.time.YearMonth

/** M4's field: the draft is the driver's own text, and the whole pesos Guardar saves are read from it (null: the notice, Guardar off). */
class IncentiveSheetTest {
    @Test fun `the draft is kept as typed and the amount is whole pesos or refused`() {
        val table = listOf(
            "" to null,
            "1800" to 1800,
            "0" to 0,
            "1500.50" to 1501,
            "1500.49" to 1500,
            "1500,50" to 1501,
            "1500." to 1500,
            "1500," to 1500,
            "1,800" to 1800,
            "1,800.00" to 1800,
            "12,345.67" to 12346,
            "1,234,567" to 1234567,
            "\$1,800.00" to 1800,
            "MX\$1,800.00" to 1800,
            "\$ 1,800.00" to 1800,
            "1,800.00 MXN" to 1800,
            " 1800 " to 1800,
            "\$1500." to 1500,
            "\$180.50" to 181,
            // Anything else in the text is not an amount: the driver sees it and the notice, nothing is repaired.
            "1,2a00" to null,
            "-500" to null,
            "1 800" to null,
            // Three decimals could be 1.8 or 1800: refused, not guessed.
            "1.800" to null,
            "1.800,00" to null,
            "1..5" to null,
            "1,80,0" to null,
            "." to null,
            "12345678" to null,
            "9999999.49" to 9999999,
            "9999999.50" to null,
        )
        for ((typed, amount) in table) {
            val draft = IncentiveSheet.draftOf(typed)
            assertEquals("the draft is the field's text", typed, draft)
            assertEquals(typed, amount, IncentiveSheet("DIDI", YearMonth.of(2026, 10), null, draft).amount)
        }
    }

    @Test fun `a draft keeps twenty characters and drops the twenty-first`() {
        assertEquals("12345678901234567890", IncentiveSheet.draftOf("123456789012345678901"))
    }
}
