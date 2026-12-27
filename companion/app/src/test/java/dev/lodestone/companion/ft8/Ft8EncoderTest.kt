// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ft8

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import kotlin.random.Random

/**
 * Slice 1 of M16 FT8 transmit: the message encoder.
 *
 * The tone lists are pinned against the pinned ft8_lib reference (docs/lodestone/ft8/PROVENANCE.md),
 * built in a throwaway container from the same pack and encode path this file ports. Every other test
 * reads the tones back with the package's own inverse conventions and the CRC that [unpackMessage]
 * checks, so a tone list that does not decode to the text that produced it fails here.
 */
class Ft8EncoderTest {
    @Test fun publishedExampleMessagesMatchThePinnedReferenceTones() {
        for ((text, tones) in referenceTones) {
            assertEquals("tones for '$text'", tones, encodeTones(text).joinToString(""))
        }
    }

    @Test fun everyToneListComesBackAsTheSameText() {
        for (text in roundTripMessages) {
            assertEquals("round trip failed for '$text'", text, roundTrip(text))
        }
    }

    @Test fun aThousandMadeUpMessagesAllRoundTrip() {
        val rng = Random(20261224)
        repeat(1_000) {
            val text = madeUpMessage(rng)
            assertEquals("round trip failed for '$text'", text, roundTrip(text))
        }
    }

    @Test fun aMessageThatWouldNotDecodeToItselfIsRefused() {
        for (text in listOf(
            "W1AW K1ABC -35", "W1AW K1ABC -31", "W1AW K1ABC ABCD",
            "W1AW K1ABC -00", "W1AW  K1ABC",
            "hello, world!", "ABCDEFGHIJKLMN"
        )) {
            assertRefused(text)
        }
    }

    @Test fun aCallThatIsNotValidIsRefused() {
        for (text in listOf("CQ NOT A CALL FN31", "NOLOWER K1ABC -12", "N0CALL K1ABC -00")) {
            assertRefused(text)
        }
    }

    @Test fun emptyTextIsRefused() {
        for (text in listOf("", "   ", "\t")) {
            assertRefused(text)
        }
    }

    private fun assertRefused(text: String) {
        try {
            encodeTones(text)
            fail("'$text' should have been refused")
        } catch (expected: IllegalArgumentException) {
            // refused as required
        }
    }

    @Test fun everyToneListHasThePublishedShape() {
        for (text in listOf("CQ W1AW FN31", "W1AW K1ABC -12", "RR73", "73", "HELLO WORLD")) {
            val tones = encodeTones(text)
            assertEquals("FT8 carries 79 tones", 79, tones.size)
            assertTrue("tone numbers are 0..7", tones.all { it in 0..7 })
            assertArrayEquals(intArrayOf(3, 1, 4, 0, 6, 5, 2), tones.slice(0..6).toIntArray())
            assertArrayEquals(intArrayOf(3, 1, 4, 0, 6, 5, 2), tones.slice(36..42).toIntArray())
            assertArrayEquals(intArrayOf(3, 1, 4, 0, 6, 5, 2), tones.slice(72..78).toIntArray())
        }
    }

    private val roundTripMessages = listOf(
        "CQ W1AW FN31", "CQ K1ABC FN42", "W1AW K1ABC -12", "K1ABC W1AW R-09", "RR73", "73",
        "HELLO WORLD", "CQ 123", "CQ ABCD", "W1AW K1ABC", "W1AW K1ABC +05", "W1AW K1ABC -30",
        "W1AW/P K1ABC", "W1AW K1ABC/P", "3DA0XYZ K1ABC", "3XA0XYZ K1ABC", "K1ABC W1AW RR73",
        "K1ABC W1AW RRR", "K1ABC W1ABC 73", "CQ W1AW", "DE K1ABC", "QRZ K1ABC", "K1ABC W1AW FN31",
        "ABCDEFGHIJKLM", "ABC", "AB", "R-09", "W1AW K1ABC RRR", "W1AW K1ABC 73", "CQ 001", "CQ 999",
        "W1AW K1ABC +00"
    )

    private val referenceTones = mapOf(
            "CQ W1AW FN31" to "3140652000000001006774623106034423003140652734564663621004325777226765323140652",
            "CQ K1ABC FN42" to "3140652000000001005476704606021533433140652736011047517007334745455133543140652",
            "W1AW K1ABC -12" to "3140652037773660505476704617461433313140652437277063756711347142416442043140652",
            "K1ABC W1AW R-09" to "3140652032247523506774623127463520143140652717665217350323557440475530713140652",
            "RR73" to "3140652372353562447225046760000017673140652404056246152637474374314323133140652",
            "73" to "3140652045704737046276136050000012663140652754471157152634013156103707373140652",
            "CQ 123" to "3140652121105032621232143771000007603140652475271036323054153210617610373140652",
            "CQ ABCD" to "3140652121105260421506242714000014253140652635763701212724137127715211553140652",
            "W1AW K1ABC" to "3140652037773660505476704617455322403140652416110547316563624446625626733140652",
            "W1AW K1ABC +05" to "3140652037773660505476704617464025513140652220316244576762335516117266303140652",
            "W1AW K1ABC -30" to "3140652037773660505476704617456331403140652705035026420312161675465310333140652",
            "W1AW/P K1ABC" to "3140652037773660405476704617455367373140652004547657634103361245037461453140652",
            "W1AW K1ABC/P" to "3140652037773660505476704667455352203140652743307711771162130447043224143140652",
            "3DA0XYZ K1ABC" to "3140652104732031505476704617455325633140652425577472327006253616611726613140652",
            "3XA0XYZ K1ABC" to "3140652675606710505476704617455330543140652507000673051330632660361367643140652",
            "K1ABC W1AW RR73" to "3140652032247523506774623117455425633140652040234621066525771401366723203140652",
            "K1ABC W1AW RRR" to "3140652032247523506774623117455533403140652610635206170700477743017442463140652",
            "K1ABC W1ABC 73" to "3140652032247523506774532617456032723140652015705141616541240263415573013140652",
            "CQ W1AW" to "3140652000000001006774623117455323743140652360432143405437535334611017713140652",
            "DE K1ABC" to "3140652000000000005476704617455332063140652731727743551365057051432675003140652",
            "QRZ K1ABC" to "3140652000000000505476704617455335043140652263470756103727712150203423743140652",
            "K1ABC W1AW FN31" to "3140652032247523506774623106034421353140652657445672624334665502035053503140652",
            "ABCDEFGHIJKLM" to "3140652111430500374705657652164015643140652704613212654236351716653462753140652",
            "ABC" to "3140652111417445311744140455000017423140652650602766116616160313117455363140652",
            "AB" to "3140652111647154570502560330000005203140652717136774661521754422267102453140652",
            "R-09" to "3140652375443013762152215370000017753140652443610603325455503717123744223140652",
            "W1AW K1ABC RRR" to "3140652037773660505476704617455530633140652225036431644766006066232567063140652",
            "W1AW K1ABC 73" to "3140652037773660505476704617456027633140652375434401716137067517514251773140652",
            "CQ 001" to "3140652121102772225652302540000001613140652324767110555270353064476721513140652",
            "CQ 999" to "3140652121105230532441046107000016223140652715157604055535753435536225023140652"
    )

    private val calls = listOf("K1ABC", "W1AW", "W1ABC", "TA6CQ", "VK2CEL", "3DA0XYZ", "3XA0XYZ", "K1A", "N2XYZ")
    private val grids = listOf("FN31", "FN42", "EM97", "AA00", "RR99")

    private fun madeUpMessage(rng: Random): String = when (rng.nextInt(10)) {
        0, 1, 2 -> "CQ ${calls[rng.nextInt(calls.size)]} ${grids[rng.nextInt(grids.size)]}"
        3, 4, 5, 6 -> {
            val extra = when (rng.nextInt(5)) {
                0 -> ""
                1 -> grids[rng.nextInt(grids.size)]
                2 -> if (rng.nextBoolean()) "RRR" else "RR73"
                3 -> "73"
                else -> report(rng)
            }
            val separator = if (extra.isEmpty()) "" else " "
            "${calls[rng.nextInt(calls.size)]} ${calls[rng.nextInt(calls.size)]}$separator$extra"
        }
        else -> freeText(rng)
    }

    private fun report(rng: Random): String {
        val value = rng.nextInt(59) - 30
        val sign = if (value < 0) "-" else "+"
        val body = sign + kotlin.math.abs(value).toString().padStart(2, '0')
        return if (rng.nextBoolean()) "R$body" else body
    }

    private fun freeText(rng: Random): String {
        val alphabet = FREE_TEXT_CHARACTERS.filter { it != ' ' }
        val length = 1 + rng.nextInt(13)
        return buildString { repeat(length) { append(alphabet[rng.nextInt(alphabet.length)]) } }
    }

    private fun roundTrip(text: String): String {
        val payload = payloadOf(encodeTones(text))
        return unpackMessage(payload, CallsignTable()) ?: error("decoder returned no message for '$text'")
    }

    /**
     * The inverse of the tone mapping and the CRC check the receive path runs: Gray value per data
     * symbol, the 91 payload bits, then the same [crc14] the decoder applies before [unpackMessage].
     */
    private fun payloadOf(tones: IntArray): ByteArray {
        require(tones.size == 79) { "FT8 carries 79 tones" }
        val bits = BooleanArray(174)
        var symbol = 0
        for (position in tones.indices) {
            if (position < 7 || position in 36..42 || position >= 72) continue
            val value = ft8Gray.indexOf(tones[position])
            for (bit in 0 until 3) bits[symbol * 3 + bit] = (value ushr (2 - bit)) and 1 == 1
            symbol++
        }
        assertEquals("58 data symbols", 58, symbol)
        val a91 = ByteArray(12)
        for (bit in 0 until 91) {
            if (bits[bit]) a91[bit / 8] = (a91[bit / 8].toInt() or (128 ushr (bit % 8))).toByte()
        }
        val received = ((a91[9].toInt() and 7) shl 11) or
            ((a91[10].toInt() and 255) shl 3) or ((a91[11].toInt() and 255) ushr 5)
        a91[9] = (a91[9].toInt() and 0xf8).toByte()
        a91[10] = 0
        assertEquals("CRC mismatch", received, crc14(a91, 82))
        return ByteArray(10) { a91[it] }
    }
}
