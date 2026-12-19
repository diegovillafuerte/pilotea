package mx.kompara.ocr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pinned to REAL OCR captures from a DiDi offer on a Samsung S25 (2026-06-11): fare $132.59,
 * pickup 6 min (1.2 km), trip 39 min (17.3 km), card payment, dynamic-fare surge line.
 */
class DidiOcrParserTest {

    private val parser = DidiOcrParser()

    // A clean capture (ocr_..585727.json).
    private val realCard = listOf(
        block("8:16", 67, 41, 142, 70),
        block("\$132.59", 83, 973, 543, 1085),
        block("1 punto(s)", 96, 1134, 306, 1194),
        block("9\$13.87 de tarifa base dinámica", 77, 1286, 882, 1336),
        block("4.84 293 viajes", 168, 1446, 527, 1499),
        block("Tarjeta bancaria verificada", 138, 1534, 756, 1580),
        block("6min (1.2km)", 139, 1692, 441, 1745),
        block("Torres Ejemplo - Avenida Supuesta,", 138, 1761, 934, 1811),
        block("39min (17.3km)", 156, 1902, 514, 1960),
        block("Priv. 26 10, Ejemplo, Prueba,", 139, 1968, 832, 2025),
    )

    @Test
    fun `parses real DiDi offer card`() {
        val card = parser.parse(realCard)!!
        // Fare is the tall block, not the $13.87 dynamic-fare line.
        assertEquals(132.59, card.fare!!, 0.001)
        assertEquals(1.2, card.pickupDistanceKm!!, 0.001)
        assertEquals(6.0, card.pickupEtaMin!!, 0.001)
        assertEquals(17.3, card.tripDistanceKm!!, 0.001)
        assertEquals(39.0, card.tripDurationMin!!, 0.001)
        assertEquals("tarjeta", card.paymentType)
        assertTrue(card.surge)
        assertEquals(DidiOcrParser.DIDI_PACKAGE, card.platform)
    }

    @Test
    fun `gross per km is sane`() {
        val card = parser.parse(realCard)!!
        val totalKm = card.pickupDistanceKm!! + card.tripDistanceKm!!
        assertEquals(7.17, card.fare!! / totalKm, 0.01) // 132.59 / 18.5
    }

    // Real "Pon Tu Precio" bid card (ocr_..21556): $89.12, pickup 5min (862m), trip 21min (10.2km),
    // multiple bid options ($96.12/$100.12/$103.12), 1.3x surge. Pickup is in METERS.
    private val realBidCard = listOf(
        block("Pon Tu Precio", 100, 700, 400, 760),
        block("\$89.12 1.3x", 80, 900, 600, 1020),
        block("4.92 639 viajes", 168, 1446, 527, 1499),
        block("Tarjeta bancaria verificada", 138, 1534, 756, 1580),
        block("5min (862m)", 139, 1692, 441, 1745),
        block("21min (10.2km)", 156, 1902, 514, 1960),
        block("Aceptar \$89.12", 200, 2150, 880, 2240),
        block("\$96.12 \$100.12 \$103.12", 200, 2280, 880, 2330),
    )

    @Test
    fun `parses Pon Tu Precio bid card with meters pickup`() {
        val card = parser.parse(realBidCard)!!
        assertEquals(89.12, card.fare!!, 0.001) // from "Aceptar $89.12", not the bid options
        assertEquals(0.862, card.pickupDistanceKm!!, 0.001) // 862m → km
        assertEquals(5.0, card.pickupEtaMin!!, 0.001)
        assertEquals(10.2, card.tripDistanceKm!!, 0.001)
        assertEquals(21.0, card.tripDurationMin!!, 0.001)
        assertEquals("bid", card.variant)
        assertTrue(card.surge) // 1.3x
    }

    /** The bid card with its headline and button amounts replaced. */
    private fun bidCard(headline: String, button: String) = realBidCard.map {
        when (it.text) {
            "\$89.12 1.3x" -> it.copy(text = headline)
            "Aceptar \$89.12" -> it.copy(text = button)
            else -> it
        }
    }

    // v5 (review A-03): the headline and the button's amount are two readings of one price. One dropped
    // digit on either would otherwise paint at once: the first reveal is a single frame.
    @Test
    fun `a button amount that disagrees with the headline withholds the fare for the frame`() {
        for (frame in listOf(bidCard("\$89.12 1.3x", "Aceptar \$9.12"), bidCard("\$9.12 1.3x", "Aceptar \$89.12"))) {
            val card = parser.parse(frame)!!
            assertNull(card.fare)
            assertTrue(card.raw.isEmpty())
            assertEquals(10.2, card.tripDistanceKm!!, 0.001)
            assertEquals("bid", card.variant)
            assertTrue("A withheld fare is still a card", parser.hasCardSignature(frame.filterNot { it.text == "21min (10.2km)" }))
        }
    }

    // v5 (A-03, round 2): a sliding "Pon Tu Precio" carousel shows the next card beside this one. Geometry and
    // amounts of two June S25 frames (other text left out): this card's own headline was read without its "$",
    // so the next card's headline, in another column, stood as the tallest amount above the legs.
    @Test
    fun `a neighbouring carousel card's headline is never this card's fare`() {
        val neighbour = listOf(block("\$98.46", 733, 621, 1008, 689), block("Pon Tu Precio", 745, 1659, 974, 1686),
            block("\$190.67", 731, 1761, 1040, 1828))
        val withButton = parser.parse(listOf(block("on Tu Precio", 13, 639, 280, 691), block("216.85 1.6x", 27, 781, 627, 881),
            block("10min (997m)", 1, 1335, 323, 1392), block("47min (8.4km)", 1, 1547, 341, 1602),
            block("Aceptar \$216.85", 198, 1821, 587, 1879), block("23.85 \$229.85 \$236.84", 13, 1994, 649, 2048)) + neighbour)!!
        assertEquals("The button, not a disagreement with the next card", 216.85, withButton.fare!!, 0.001)
        // The button's amount read without its cents: no reading of this card's price at all.
        val noButton = parser.parse(listOf(block("Tu Precio", 13, 644, 212, 685), block("90.67", 34, 781, 338, 881),
            block("in (973m)", 11, 1334, 228, 1391), block("min (12.7km)", 0, 1548, 290, 1602),
            block("Aceptar \$190", 129, 1827, 438, 1877), block("\$98.46 Ox1.6", 527, 621, 971, 687)))!!
        assertNull("Never the next card's headline", noButton.fare)
    }

    @Test
    fun `the counter-offer prices are never the headline`() {
        val noHeadline = realBidCard.filterNot { it.text == "\$89.12 1.3x" }
        assertEquals("The button alone is the fare", 89.12, parser.parse(noHeadline)!!.fare!!, 0.001)
        val neither = noHeadline.filterNot { it.text.startsWith("Aceptar") }
        assertTrue(parser.hasCardSignature(neither))
        assertNull("A higher bid option below the legs is not the fare", parser.parse(neither)!!.fare)
    }

    @Test
    fun `recovers a ×10 km leg whose decimal point OCR dropped, leaving meters intact`() {
        // The DiDi mirror of the Uber decimal-loss fix. From the live $200.85 offer (2026-06-15) whose
        // real 11.3 km trip flickered separator-less to "113km": it must read 11.3 km, not 113 km
        // (~10× net $/km error → a good ride shown RED). The pickup is in METERS ("862m") and must stay
        // a genuine integer (0.862 km) — meters are never a dropped decimal.
        val decimalDropped = listOf(
            block("\$200.85", 83, 973, 543, 1085),
            block("5min (862m)", 139, 1692, 441, 1745),
            block("59min (113km)", 156, 1902, 514, 1960),
            block("Aceptar \$200.85", 200, 2150, 880, 2240),
        )
        val card = parser.parse(decimalDropped)!!
        assertEquals(200.85, card.fare!!, 0.001)
        assertEquals(0.862, card.pickupDistanceKm!!, 0.001) // meters untouched
        assertEquals(5.0, card.pickupEtaMin!!, 0.001)
        assertEquals(11.3, card.tripDistanceKm!!, 0.001) // "113" → 11.3, not 113.0
        assertEquals(59.0, card.tripDurationMin!!, 0.001)
    }

    @Test
    fun `non-offer screen yields null`() {
        val home = listOf(
            block("La Inventada", 134, 866, 393, 903),
            block("Ficticia", 676, 548, 839, 585),
            block("MEX-5D", 1038, 2, 1066, 124),
        )
        assertNull(parser.parse(home))
    }

    @Test
    fun `fare with only one leg recognizes an unknown incomplete offer`() {
        val partial = listOf(
            block("\$132.59", 83, 973, 543, 1085),
            block("6min (1.2km)", 139, 1692, 441, 1745),
        )
        assertNull(parser.parse(partial)!!.tripDistanceKm)
        assertEquals("UNCONFIRMED", parser.parse(partial)!!.paymentBasis)
    }

    @Test
    fun `garbled card frame keeps the signature (B-077)`() {
        // A garbled duration preserves its readable distance and card presence.
        val garbled = listOf(
            block("\$132.59", 83, 973, 543, 1085),
            block("1nmin (1.2km)", 139, 1692, 441, 1745),
            block("39min (17.3km)", 156, 1902, 514, 1960),
        )
        assertNull(parser.parse(listOf(garbled[0], garbled[1]))!!.pickupEtaMin) // preserve distance, no guessed time
        assertTrue(parser.hasCardSignature(garbled))
    }

    @Test
    fun `idle map screen has no card signature (B-077)`() {
        // The wallet pill matches the fare regex but there is no leg line — must NOT read as a card.
        val idle = listOf(
            block("\$0.00", 400, 80, 520, 130),
            block("Buscando", 134, 866, 393, 903),
            block("MEX-95", 1038, 2, 1066, 124),
        )
        assertNull(parser.parse(idle))
        assertEquals(false, parser.hasCardSignature(idle))
    }

    @Test
    fun `rejects the zero wallet pill as a fare even with legs present`() {
        // Harder than the idle-screen case: a "$0.00" pill alongside two real-looking legs must still
        // read as "no card". The fare guard (>0), not just the missing-leg guard, has to reject it.
        val zeroFareWithLegs = listOf(
            block("\$0.00", 400, 80, 520, 130),
            block("6min (1.2km)", 139, 1692, 441, 1745),
            block("24min (4km)", 156, 1902, 514, 1960),
        )
        assertNull(parser.parse(zeroFareWithLegs))
        // ...and it is not a live-card signature, so the chip HIDES rather than pinning a stale
        // verdict (codex review: keep hasCardSignature consistent with the >0 fare guard).
        assertEquals(false, parser.hasCardSignature(zeroFareWithLegs))
    }

    @Test
    fun `does not manufacture a zero card from a cross-app Uber frame`() {
        // Driver is in DiDi; an Uber broadcast pops. Its only bare "$" is the "$0.00" earnings pill,
        // and its two legs match DiDi's leg regex — exactly the frame that used to emit a $0 DiDi
        // verdict. With the fare guard, DiDi stays silent (Uber owns this screen).
        val uberBroadcastOverDidi = listOf(
            block("MXN119.68", 64, 700, 540, 770), // Uber fare — not a bare "$"
            block("\$0.00", 280, 120, 460, 175), // Uber earnings pill — bare "$"
            block("A 9 min (2.1 km)", 190, 980, 540, 1030),
            block("Viaje: 36 min (12.4 km)", 191, 1100, 690, 1150),
        )
        assertNull(parser.parse(uberBroadcastOverDidi))
    }

    @Test
    fun `known standard surge and bid offers quote estimated driver payment`() {
        for (frame in listOf(realCard, realBidCard, realCard.filterNot { it.text.contains("dinámica") })) {
            assertEquals("DRIVER_PAYMENT", parser.parse(frame)!!.paymentBasis)
        }
    }

    @Test
    fun `missing fare recognizes C4 without substituting the smaller surge amount`() {
        val frame = realCard.filterNot { it.text == "\$132.59" } + block("Aceptar", 200, 2150, 880, 2240)
        val card = parser.parse(frame)!!
        assertTrue(parser.hasCardSignature(frame))
        assertNull(card.fare)
        assertEquals(17.3, card.tripDistanceKm!!, 0.001)
        assertEquals("DRIVER_PAYMENT", card.paymentBasis)
    }

    @Test
    fun `zero wallet pill cannot hide a missing-fare DiDi offer`() {
        val frame = realCard.filterNot { it.text == "\$132.59" } +
            block("Aceptar", 200, 2150, 880, 2240) + block("\$0.00", 300, 70, 450, 110)
        val card = parser.parse(frame)!!
        assertNull(card.fare)
        assertEquals("DRIVER_PAYMENT", card.paymentBasis)
        assertTrue(parser.hasCardSignature(frame))
    }

    @Test
    fun `missing times preserve both distances for C5`() {
        val frame = listOf(block("\$148.00", 80, 800, 400, 900), block("— min (2.0km)", 80, 1000, 400, 1040),
            block("— min (10.0km)", 80, 1100, 400, 1140), block("Aceptar \$148.00", 80, 1200, 400, 1240))
        val card = parser.parse(frame)!!
        assertEquals(2.0, card.pickupDistanceKm!!, 0.001)
        assertEquals(10.0, card.tripDistanceKm!!, 0.001)
        assertNull(card.pickupEtaMin)
        assertNull(card.tripDurationMin)
        assertEquals("DRIVER_PAYMENT", card.paymentBasis)
    }

    @Test
    fun `unknown DiDi offer structure stays unconfirmed`() {
        val card = parser.parse(listOf(block("DiDi nueva modalidad", 80, 700, 400, 750),
            block("Aceptar \$148.00", 80, 1200, 400, 1240)))!!
        assertEquals("UNCONFIRMED", card.paymentBasis)
        assertNull(card.tripDistanceKm)
    }

    // 0.2.17 guard (parser unchanged): the counter-offer price row, one OCR block holding all three
    // prices below Aceptar (S25 2026-11-06, bounds verbatim), is never the fare or its drawn bounds.
    @Test
    fun `counter-offer price rows never become the fare or its bounds`() {
        for ((row, fare) in listOf(block("\$42.58 \$43.58 \$45.58", 98, 1996, 795, 2045) to 41.58,
            block("E\$35.42 \$36.42 \$37.42", 0, 1991, 792, 2051) to 34.42)) {
            val card = parser.parse(listOf(block("X Rechazo permitido", 479, 156, 993, 212),
                block("Pon Tu Precio", 104, 471, 420, 529), block("\$%.2f".format(java.util.Locale.US, fare), 12, 618, 472, 730),
                block("8 min (1.2 km)", 176, 1337, 483, 1394), block("14 min (2.1 km)", 150, 1547, 502, 1601),
                block("Aceptar \$%.2f".format(java.util.Locale.US, fare), 357, 1823, 717, 1882), row))!!
            assertEquals(fare, card.fare!!, 0.001)
            assertEquals(mx.kompara.parsers.model.OfferContentBounds(12, 618, 472, 730), card.fareBounds)
            assertEquals(2.1, card.tripDistanceKm!!, 0.001)
        }
    }

    // Review A-03 (round 2): a supplement line names an amount of its own under the headline. The real S25 Más Rápido
    // card (no Aceptar amount) and a real "adicionales" card (bounds verbatim, addresses left out); the headline lost its
    // "$", as OCR sometimes reads it. The supplement is never the fare or where it is drawn, but still marks the card.
    private val masRapido = listOf(block("X", 957, 163, 997, 200), block("Más Rápido", 104, 836, 371, 888),
        block("\$152.36", 84, 973, 541, 1085), block("1 punto", 97, 1135, 249, 1188),
        block("9 \$30.46 de tarifa Más Rápido", 77, 1287, 830, 1335), block("Tarjeta bancaria verificada", 150, 1532, 768, 1580),
        block("6 min (688 m)", 152, 1694, 495, 1746), block("54 min (13.1 km)", 165, 1902, 536, 1956))
    private val adicionales = listOf(block("X", 957, 162, 998, 202), block("\$175.56 1.2x", 83, 879, 760, 991),
        block("1 punto", 98, 1044, 248, 1094), block("9 \$21.00 adicionales", 77, 1194, 605, 1244),
        block("Tarjeta bancaria verificada", 150, 1532, 768, 1580), block("7 min (1.2 km)", 151, 1692, 480, 1748),
        block("56 min (13.3 km)", 152, 1903, 555, 1955))

    @Test
    fun `a supplement line is never the fare or its bounds, yet still marks the card`() {
        for ((frame, headline) in listOf(masRapido to "\$152.36", adicionales to "\$175.56 1.2x")) {
            val clean = parser.parse(frame)!!
            assertEquals(headline, headline.removePrefix("$").substringBefore(' ').toDouble(), clean.fare!!, 0.001)
            val unread = frame.map { if (it.text == headline) it.copy(text = headline.removePrefix("$")) else it }
            assertTrue(headline, parser.hasCardSignature(unread))
            val card = parser.parse(unread)!!
            assertNull("$headline: no fare from the supplement", card.fare)
            assertNull("$headline: the supplement is not where the fare is drawn", card.fareBounds)
            assertEquals(2, listOfNotNull(card.pickupDistanceKm, card.tripDistanceKm).size)
        }
    }

    // Codex reader 2, blocker 3: OCR may cut the supplement line into adjacent boxes on its row, the amount in one and
    // its words in the next (none of the 836 saved DiDi frames with a supplement did; modeled on the recorded row). The
    // row decides, as for a rate: the amount is never the fare or where it is drawn, and still marks the card.
    @Test
    fun `a supplement split over adjacent boxes of its row is never the fare or its bounds, yet still marks the card`() {
        val split = masRapido.flatMap {
            if (it.text.startsWith("9 \$30.46")) listOf(block("9 \$30.46", 77, 1287, 300, 1335),
                block("de tarifa Más Rápido", 318, 1289, 830, 1333)) else listOf(it)
        }
        assertEquals(152.36, parser.parse(split)!!.fare!!, 0.001)
        val unread = split.map { if (it.text == "\$152.36") it.copy(text = "152.36") else it }
        assertTrue(parser.hasCardSignature(unread))
        val card = parser.parse(unread)!!
        assertNull("No fare from the supplement", card.fare)
        assertNull("The supplement is not where the fare is drawn", card.fareBounds)
        assertEquals(2, listOfNotNull(card.pickupDistanceKm, card.tripDistanceKm).size)
    }

    private fun block(text: String, l: Int, t: Int, r: Int, b: Int) =
        OcrBlock(text, OcrBounds(l, t, r, b))
}
