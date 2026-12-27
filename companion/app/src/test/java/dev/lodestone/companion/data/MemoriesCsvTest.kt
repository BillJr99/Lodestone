// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

import dev.lodestone.companion.protocol.ChannelRecord
import org.junit.Assert.*
import org.junit.Test

class MemoriesCsvTest {

    private fun channel(
        number: Int,
        name: String,
        rx10Hz: Long,
        tx10Hz: Long = rx10Hz,
        split: Boolean = false,
        rxOnly: Boolean = false,
        mode: String = "FM",
        rxToneTenths: Int = 0,
        txToneTenths: Int = 0,
        comment: String = "",
    ) = MemoryChannel(number, name, rx10Hz, tx10Hz, split, rxOnly, mode, rxToneTenths, txToneTenths, comment)

    /** Twenty channels covering every mode, both offset directions, split, receive-only and the tone directions. */
    private fun twenty(): List<MemoryChannel> = listOf(
        channel(1, "SIMPLEX", 14_652_000),
        channel(2, "RPT MINUS", 14_694_000, 14_634_000, mode = "FM", rxToneTenths = 1413, txToneTenths = 1413),
        channel(3, "RPT PLUS", 14_706_000, 14_766_000, mode = "NFM", rxToneTenths = 1273, txToneTenths = 1273),
        channel(4, "TONESQL", 14_523_000, 14_463_000, rxToneTenths = 1072, txToneTenths = 1072),
        channel(5, "TX TONE", 44_425_000, 44_925_000, txToneTenths = 1318),
        channel(6, "RX TONE", 44_210_000, 44_710_000, rxToneTenths = 1148),
        channel(7, "CROSS", 14_670_000, 14_610_000, rxToneTenths = 1000, txToneTenths = 1413),
        channel(8, "SPLIT", 22_464_000, 22_350_000, split = true, mode = "FM"),
        channel(9, "RX ONLY", 16_255_000, rxOnly = true, mode = "NAM"),
        channel(10, "WX", 1_625_500, mode = "NAM", comment = "weather"),
        channel(11, "AIR", 11_800_000, mode = "AM"),
        channel(12, "CW HF", 720_000, mode = "CW"),
        channel(13, "USB HF", 1_420_000, mode = "USB"),
        channel(14, "LSB HF", 390_000, mode = "LSB"),
        channel(15, "WFM", 881_000, mode = "WFM"),
        channel(16, "MARINE", 15_680_000, mode = "FM", comment = "channel 16, quoted, comma"),
        channel(17, "NARROW", 46_256_250, 46_756_250, mode = "NFM"),
        channel(18, "OFFSET", 44_325_000, 44_825_000, rxToneTenths = 885, txToneTenths = 885),
        channel(19, "PLus TONE", 14_755_500, 14_755_500, txToneTenths = 2035),
        channel(20, "LAST", 44_500_000, 44_500_000, mode = "FM"),
    )

    @Test fun roundTripOfTwentyChannels() {
        val channels = twenty()
        val text = MemoriesCsv.write(channels)
        val result = MemoriesCsv.parse(text)
        assertTrue(result.problems.toString(), result.problems.isEmpty())
        assertEquals(channels, result.channels)
    }

    @Test fun unknownColumnsAreIgnored() {
        val csv = "Location,Name,Frequency,Duplex,Offset,Tone,rToneFreq,cToneFreq,Mode,Comment,Colour,Owner\n" +
            "1,W3XYZ,146.520000,,,,,,FM,Simplex,red,bill\n"
        val result = MemoriesCsv.parse(csv)
        assertTrue(result.problems.toString(), result.problems.isEmpty())
        assertEquals(listOf(channel(1, "W3XYZ", 14_652_000, comment = "Simplex")), result.channels)
    }

    @Test fun badRowIsReportedWithItsLineNumber() {
        val csv = "Location,Name,Frequency,Duplex,Offset,Tone,rToneFreq,cToneFreq,Mode,Comment\n" +
            "1,W3XYZ,146.520000,,,,,,FM,ok\n" +
            "2,BADROW,not-a-frequency,,,,,,FM,bad\n" +
            "3,AFTER,147.000000,,,,,,FM,ok\n"
        val result = MemoriesCsv.parse(csv)
        assertEquals(listOf(1, 3), result.channels.map { it.number })
        assertEquals(1, result.problems.size)
        assertTrue(result.problems[0], result.problems[0].startsWith("Line 3:"))
    }

    @Test fun locationIsBoundedByTheRadioRecord() {
        val csv = "Location,Name,Frequency\n" +
            "0,LOW,146.520000\n" +
            "${ChannelRecord.MAX_CHANNELS + 1},HIGH,146.520000\n" +
            "${ChannelRecord.MAX_CHANNELS},TOP,146.520000\n"
        val result = MemoriesCsv.parse(csv)
        assertEquals(listOf(ChannelRecord.MAX_CHANNELS), result.channels.map { it.number })
        assertEquals(2, result.problems.size)
        assertTrue(result.problems.all { it.startsWith("Line ") })
    }
}
