package mx.kompara.ocr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * DiDi prints whole kilometres with no decimal on some cards (`59 min (30 km)`), and OCR can also drop
 * the point from a decimal (`31 min (50 km)` among `31 min (5.0 km)`). A km token of two or more digits
 * with no separator has two readings, as printed and with the point restored. A reading is plausible
 * from 5 to 110 km/h at the row's own minutes (the bounds' evidence: `DidiOcrParser.MIN_READING_KMH`,
 * review A-01). The one plausible reading wins; when both are plausible, neither is, or the minutes are
 * unread, the distance is withheld: no verdict from a guess. Per row, per frame, no memory. A token
 * with its separator, a single digit and metres are read as printed.
 */
class DidiWholeKmTest {
    private val parser = DidiOcrParser()

    private fun card(fare: String, pickup: String, trip: String) = parser.parse(listOf(
        block(fare, 83, 973, 543, 1085),
        block(pickup, 139, 1692, 441, 1745),
        block(trip, 156, 1902, 514, 1960),
    ))!!

    /** The trip row of an otherwise ordinary card. */
    private fun trip(row: String) = card("\$99.00", "5 min (1.2 km)", row)

    private fun assertTripKm(row: String, km: Double) = assertEquals(row, km, trip(row).tripDistanceKm!!, 0.001)

    private fun assertTripWithheld(row: String) = assertNull(row, trip(row).tripDistanceKm)

    // DidiIconGlueTest's geometry: a row at [left], its address line in the text column at 152.
    private fun gluedCard(text: String, left: Int) = parser.parse(listOf(
        block("\$81.90", 84, 972, 481, 1086),
        block(text, left, 1700, left + 420, 1756),
        block("Calle Inventada 123", 152, 1770, 900, 1818),
    ))!!

    @Test fun `a 30 km trip on a June card reads 30, not 3`() {
        val read = card("\$180.79", "5 min (1.2 km)", "59 min (30 km)")
        assertEquals(1.2, read.pickupDistanceKm!!, 0.001)
        assertEquals(30.0, read.tripDistanceKm!!, 0.001)
        assertEquals(59.0, read.tripDurationMin!!, 0.001)
    }

    @Test fun `a 16 km trip behind a metres pickup reads 16, not 1_6`() {
        val read = card("\$75.13", "4 min (749 m)", "25 min (16 km)")
        assertEquals(0.749, read.pickupDistanceKm!!, 0.001)
        assertEquals(16.0, read.tripDistanceKm!!, 0.001)
    }

    @Test fun `a 13 km trip reads 13, not 1_3`() {
        val read = card("\$139.39", "7 min (1.5 km)", "55 min (13 km)")
        assertEquals(1.5, read.pickupDistanceKm!!, 0.001)
        assertEquals(13.0, read.tripDistanceKm!!, 0.001)
    }

    /** Review A-01: 30 km in 29 minutes (62 km/h) is a highway trip, 3 km in 29 minutes (6.2 km/h) a jam. */
    @Test fun `a fast whole-km trip is withheld, never read 3 km`() {
        val read = card("\$180.79", "5 min (1.2 km)", "29 min (30 km)")
        assertNull(read.tripDistanceKm)
        assertEquals(29.0, read.tripDurationMin!!, 0.001)
        assertEquals(1.2, read.pickupDistanceKm!!, 0.001)
        assertEquals(180.79, read.fare!!, 0.001)
        assertEquals("Both legs were read: still a known offer shape", "DRIVER_PAYMENT", read.paymentBasis)
    }

    @Test fun `when both readings are plausible the distance is withheld`() {
        assertTripWithheld("19 min (20 km)")
        assertTripWithheld("20 min (20 km)")
        assertTripWithheld("30 min (30 km)")
        assertTripWithheld("120 min (105 km)") // three digits: 52.5 or 5.25 km/h
        assertTripWithheld("31 min (50 km)") // a real June frame (true 5.0): 96.8 or 9.7 km/h
    }

    @Test fun `the plausible band is 5 to 110 km per hour, both ends included`() {
        assertTripWithheld("60 min (50 km)") // 5.0 km at exactly 5 km/h
        assertTripKm("60 min (49 km)", 49.0) // 4.9 km would be under 5 km/h
        assertTripWithheld("30 min (55 km)") // 55 km at exactly 110 km/h
        assertTripKm("30 min (56 km)", 5.6) // 56 km would be 112 km/h
    }

    @Test fun `an implausibly fast printed reading gets its point back`() {
        assertTripKm("47 min (122 km)", 12.2) // 156 km/h as printed
        val read = card("\$99.00", "14 min (75 km)", "39 min (17.3 km)") // a real June pickup, 321 km/h as printed
        assertEquals(7.5, read.pickupDistanceKm!!, 0.001)
    }

    @Test fun `when neither reading is plausible the distance is withheld`() {
        assertTripWithheld("243 min (14 km)") // 3.5 or 0.35 km/h
        assertTripWithheld("1 min (25 km)") // 1,500 or 150 km/h
    }

    @Test fun `unread minutes cannot choose, so the distance is withheld`() {
        val read = trip("— min (30 km)")
        assertNull(read.tripDistanceKm)
        assertNull(read.tripDurationMin)
    }

    @Test fun `the rule sees the minutes after the icon is stripped`() {
        val read = gluedCard("925 min (16 km)", 97)
        assertEquals(25.0, read.pickupEtaMin!!, 0.001)
        assertEquals(16.0, read.pickupDistanceKm!!, 0.001)
    }

    @Test fun `questioned minutes that stay unread withhold the distance`() {
        val read = gluedCard("900 min (12 km)", 156)
        assertNull(read.pickupEtaMin)
        assertNull(read.pickupDistanceKm)
    }

    /** On the raw 912 minutes neither reading is plausible; on the row's true 12 minutes both are (70 or 7 km/h). */
    @Test fun `a stripped icon gives the minutes the band judges with`() {
        val read = gluedCard("912 min (14 km)", 97)
        assertEquals(12.0, read.pickupEtaMin!!, 0.001)
        assertNull(read.pickupDistanceKm)
    }

    @Test fun `both legs of a card are decided on their own minutes`() {
        val read = card("\$50.63", "5 min (16km)", "59 min (30 km)")
        assertEquals(1.6, read.pickupDistanceKm!!, 0.001)
        assertEquals(30.0, read.tripDistanceKm!!, 0.001)
    }

    @Test fun `a single digit is never given a point`() {
        assertTripKm("8 min (2 km)", 2.0)
        assertTripKm("1 min (9 km)", 9.0)
    }

    @Test fun `a printed decimal is never touched, however fast`() {
        assertTripKm("9 min (16.4 km)", 16.4)
        assertTripKm("5 min (16.4 km)", 16.4) // 197 km/h
        assertTripKm("5 min (16,4 km)", 16.4)
    }

    @Test fun `metres are never touched`() {
        assertTripKm("25 min (16 m)", 0.016)
    }

    private fun block(text: String, l: Int, t: Int, r: Int, b: Int) = OcrBlock(text, OcrBounds(l, t, r, b))
}
