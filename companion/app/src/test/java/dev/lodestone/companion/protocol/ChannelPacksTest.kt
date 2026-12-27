// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** The four built-in US packs, as the radio's `packs.rs` has them, and the records the app writes. */
class ChannelPacksTest {
    @Test fun theFourUsPacksHaveTheRadioRowCount() {
        assertEquals(4, ChannelPacks.all.size)
        assertEquals(4, ChannelPacks.byId(ChannelPackId.Calling).rows.size)
        assertEquals(5, ChannelPacks.byId(ChannelPackId.Airband).rows.size)
        assertEquals(51, ChannelPacks.byId(ChannelPackId.Marine).rows.size)
        assertEquals(40, ChannelPacks.byId(ChannelPackId.Cb).rows.size)
    }

    @Test fun callingRecordsUseTheRowZoneModeStepAndWideFilter() {
        val rec = ChannelPacks.records(ChannelPackId.Calling, zone = 3, numbers = listOf(10, 11, 12, 13))
        assertEquals(4, rec.size)
        val r = Reader(rec[0])
        assertEquals(ChannelRecord.LEN, rec[0].size)
        assertEquals(10, r.u16())
        assertEquals(3, r.u16())
        assertEquals(2_960_000L, r.u32()) // 29.600 MHz in 10 Hz units
        assertEquals("10m", String(r.bytes(16), Charsets.US_ASCII).trimEnd(' ', '\u0000'))
        assertEquals(0, r.u8()) // FM
        assertEquals(0, r.u8()) // wide
        r.u16(); r.u16(); r.u32() // tones + offset
        assertEquals(0, r.u8()) // power
        assertEquals(ChannelPacks.STEP_12K5, r.u8())
    }

    @Test fun airbandRecordsAreReceiveOnlyWithNarrowAmAndThe25kStep() {
        val rec = ChannelPacks.records(ChannelPackId.Airband, zone = 0, numbers = (0 until 5).toList())
        val r = Reader(rec[0])
        r.u16(); r.u16()
        assertEquals(12_150_000L, r.u32()) // 121.500 MHz
        r.bytes(16)
        assertEquals(ChannelRecord.NAM, r.u8())
        assertEquals(1, r.u8()) // narrow
        r.u16(); r.u16(); r.u32()
        assertEquals(0, r.u8()) // power
        assertEquals(ChannelPacks.STEP_25K, r.u8())
        assertEquals(4, r.u8()) // squelch
        assertEquals(0, r.u8()) // busy
        assertEquals(0, r.u8()) // reverse | split
        assertEquals(ChannelRecord.FLAG_RX_ONLY, r.u8())
    }

    @Test fun theMarineAndCbPacksAreAllReceiveOnly() {
        for (id in listOf(ChannelPackId.Marine, ChannelPackId.Cb)) {
            val records = ChannelPacks.records(id, 0, (0 until ChannelPacks.byId(id).rows.size).toList())
            assertTrue(records.isNotEmpty())
            for (rec in records) {
                val r = Reader(rec)
                r.u16(); r.u16(); r.u32(); r.bytes(16)
                r.u8(); r.u8(); r.u16(); r.u16(); r.u32(); r.u8(); r.u8(); r.u8(); r.u8(); r.u8()
                assertEquals("${id.label} row must carry the receive-only flag", ChannelRecord.FLAG_RX_ONLY, r.u8())
            }
            assertTrue(ChannelPacks.byId(id).rows.all { it.rxOnly })
        }
        assertFalse(ChannelPacks.byId(ChannelPackId.Calling).rows.any { it.rxOnly })
    }

    @Test fun cbChannelsRun26_965To27_405InSectionOrder() {
        val rows = ChannelPacks.byId(ChannelPackId.Cb).rows
        assertEquals(2_696_500L, rows.first().freq10Hz)
        assertEquals(2_740_500L, rows.last().freq10Hz)
        assertEquals("CB1", rows.first().name)
        assertEquals("CB40", rows.last().name)
    }

    @Test fun everyMarineRowMatchesTheRadioPack() {
        // Copied from crates/ferrite-app/src/packs.rs MARINE, not from ChannelPacks.kt.
        val expected = listOf(
            "1001" to 15_605_000L, "1005" to 15_625_000L, "06" to 15_630_000L,
            "1007" to 15_635_000L, "08" to 15_640_000L, "09" to 15_645_000L,
            "10" to 15_650_000L, "11" to 15_655_000L, "12" to 15_660_000L,
            "13" to 15_665_000L, "14" to 15_670_000L, "15" to 15_675_000L,
            "16" to 15_680_000L, "17" to 15_685_000L, "1018" to 15_690_000L,
            "1019" to 15_695_000L, "20" to 16_160_000L, "1020" to 15_700_000L,
            "1021" to 15_705_000L, "1022" to 15_710_000L, "1023" to 15_715_000L,
            "24" to 16_180_000L, "25" to 16_185_000L, "26" to 16_190_000L,
            "27" to 16_195_000L, "28" to 16_200_000L, "1063" to 15_617_500L,
            "1065" to 15_627_500L, "1066" to 15_632_500L, "67" to 15_637_500L,
            "68" to 15_642_500L, "69" to 15_647_500L, "70" to 15_652_500L,
            "71" to 15_657_500L, "72" to 15_662_500L, "73" to 15_667_500L,
            "74" to 15_672_500L, "77" to 15_687_500L, "1078" to 15_692_500L,
            "1079" to 15_697_500L, "1080" to 15_702_500L, "1081" to 15_707_500L,
            "1082" to 15_712_500L, "1083" to 15_717_500L, "84" to 16_182_500L,
            "85" to 16_187_500L, "86" to 16_192_500L, "87" to 15_737_500L,
            "88" to 15_742_500L, "AIS 1" to 16_197_500L, "AIS 2" to 16_202_500L,
        )
        val rows = ChannelPacks.byId(ChannelPackId.Marine).rows
        assertEquals(expected.map { it.first }, rows.map { it.name })
        expected.forEachIndexed { i, (name, freq) ->
            assertEquals("Marine $name", freq, rows[i].freq10Hz)
        }
    }

    @Test fun everyCbRowMatchesTheRadioPack() {
        // Copied from crates/ferrite-app/src/packs.rs US_CB, not from ChannelPacks.kt.
        val expected = listOf(
            "CB1" to 2_696_500L, "CB2" to 2_697_500L, "CB3" to 2_698_500L,
            "CB4" to 2_700_500L, "CB5" to 2_701_500L, "CB6" to 2_702_500L,
            "CB7" to 2_703_500L, "CB8" to 2_705_500L, "CB9" to 2_706_500L,
            "CB10" to 2_707_500L, "CB11" to 2_708_500L, "CB12" to 2_710_500L,
            "CB13" to 2_711_500L, "CB14" to 2_712_500L, "CB15" to 2_713_500L,
            "CB16" to 2_715_500L, "CB17" to 2_716_500L, "CB18" to 2_717_500L,
            "CB19" to 2_718_500L, "CB20" to 2_720_500L, "CB21" to 2_721_500L,
            "CB22" to 2_722_500L, "CB23" to 2_725_500L, "CB24" to 2_723_500L,
            "CB25" to 2_724_500L, "CB26" to 2_726_500L, "CB27" to 2_727_500L,
            "CB28" to 2_728_500L, "CB29" to 2_729_500L, "CB30" to 2_730_500L,
            "CB31" to 2_731_500L, "CB32" to 2_732_500L, "CB33" to 2_733_500L,
            "CB34" to 2_734_500L, "CB35" to 2_735_500L, "CB36" to 2_736_500L,
            "CB37" to 2_737_500L, "CB38" to 2_738_500L, "CB39" to 2_739_500L,
            "CB40" to 2_740_500L,
        )
        val rows = ChannelPacks.byId(ChannelPackId.Cb).rows
        assertEquals(expected.map { it.first }, rows.map { it.name })
        expected.forEachIndexed { i, (name, freq) ->
            assertEquals("CB $name", freq, rows[i].freq10Hz)
        }
    }

    @Test fun aPackNeedsEveryNumberItWrites() {
        try {
            ChannelPacks.records(ChannelPackId.Marine, 0, (0 until 10).toList())
            fail("expected a refusal when too few numbers are given")
        } catch (_: IllegalArgumentException) {
        }
    }
}
