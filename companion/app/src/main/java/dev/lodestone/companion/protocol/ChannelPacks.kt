// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.protocol

/**
 * The four built-in US channel packs the radio loads from `MENU 0 2 7`
 * (crates/ferrite-app/src/packs.rs): Calling, Airband, Marine and US CB. The app generates the same
 * channel records on the phone and writes them with the existing `WRITE_MANY` channel path, so the
 * radio keeps only its write guard. Nothing here tunes a slot or transmits; the Airband, Marine and
 * CB packs are receive-only and carry the flag.
 */
enum class ChannelPackId(val label: String, val note: String) {
    Calling("Calling", "US amateur FM calling frequencies. Transmitting requires a license."),
    Airband("Airband", "Aviation distress and common traffic frequencies, receive only."),
    Marine("Marine", "US VHF marine ship-receive channels, receive only."),
    Cb("US CB", "FCC Citizens Band 40 AM channels, receive only."),
}

/** One row of a pack: a name, a frequency in 10 Hz, a mode, a step and its receive-only flag. */
data class PackRow(val name: String, val freq10Hz: Long, val mode: Int, val step: Int, val rxOnly: Boolean)

/** A built-in starter pack. */
data class ChannelPack(val id: ChannelPackId, val rows: List<PackRow>)

object ChannelPacks {
    /** `STEP_12K5` (10), `STEP_5K` (6), `STEP_25K` (11) and `STEP_10K` (9) from the radio's `STEPS`. */
    const val STEP_5K = 6
    const val STEP_10K = 9
    const val STEP_12K5 = 10
    const val STEP_25K = 11

    private const val MODE_FM = 0
    private const val MODE_AM = 2
    private const val MODE_NAM = ChannelRecord.NAM

    private fun mhz(x: Int): Long = x * 100_000L

    private fun ch(name: String, freq: Long, mode: Int, step: Int) = PackRow(name, freq, mode, step, false)
    private fun rx(name: String, freq: Long, mode: Int, step: Int) = PackRow(name, freq, mode, step, true)

    private val CALLING = listOf(
        ch("10m", mhz(29) + 60_000, MODE_FM, STEP_12K5),
        ch("6m", mhz(52) + 52_500, MODE_FM, STEP_12K5),
        ch("2m", mhz(146) + 52_000, MODE_FM, STEP_5K),
        ch("70cm", mhz(446), MODE_FM, STEP_12K5),
    )

    private val AIRBAND = listOf(
        rx("121.5", mhz(121) + 50_000, MODE_NAM, STEP_25K),
        rx("122.7", mhz(122) + 70_000, MODE_NAM, STEP_25K),
        rx("122.8", mhz(122) + 80_000, MODE_NAM, STEP_25K),
        rx("122.9", mhz(122) + 90_000, MODE_NAM, STEP_25K),
        rx("243.0", mhz(243), MODE_NAM, STEP_25K),
    )

    private val MARINE = listOf(
        rx("1001", mhz(156) + 5_000, MODE_FM, STEP_25K),
        rx("1005", mhz(156) + 25_000, MODE_FM, STEP_25K),
        rx("06", mhz(156) + 30_000, MODE_FM, STEP_25K),
        rx("1007", mhz(156) + 35_000, MODE_FM, STEP_25K),
        rx("08", mhz(156) + 40_000, MODE_FM, STEP_25K),
        rx("09", mhz(156) + 45_000, MODE_FM, STEP_25K),
        rx("10", mhz(156) + 50_000, MODE_FM, STEP_25K),
        rx("11", mhz(156) + 55_000, MODE_FM, STEP_25K),
        rx("12", mhz(156) + 60_000, MODE_FM, STEP_25K),
        rx("13", mhz(156) + 65_000, MODE_FM, STEP_25K),
        rx("14", mhz(156) + 70_000, MODE_FM, STEP_25K),
        rx("15", mhz(156) + 75_000, MODE_FM, STEP_25K),
        rx("16", mhz(156) + 80_000, MODE_FM, STEP_25K),
        rx("17", mhz(156) + 85_000, MODE_FM, STEP_25K),
        rx("1018", mhz(156) + 90_000, MODE_FM, STEP_25K),
        rx("1019", mhz(156) + 95_000, MODE_FM, STEP_25K),
        rx("20", mhz(161) + 60_000, MODE_FM, STEP_25K),
        rx("1020", mhz(157), MODE_FM, STEP_25K),
        rx("1021", mhz(157) + 5_000, MODE_FM, STEP_25K),
        rx("1022", mhz(157) + 10_000, MODE_FM, STEP_25K),
        rx("1023", mhz(157) + 15_000, MODE_FM, STEP_25K),
        rx("24", mhz(161) + 80_000, MODE_FM, STEP_25K),
        rx("25", mhz(161) + 85_000, MODE_FM, STEP_25K),
        rx("26", mhz(161) + 90_000, MODE_FM, STEP_25K),
        rx("27", mhz(161) + 95_000, MODE_FM, STEP_25K),
        rx("28", mhz(162), MODE_FM, STEP_25K),
        rx("1063", mhz(156) + 17_500, MODE_FM, STEP_25K),
        rx("1065", mhz(156) + 27_500, MODE_FM, STEP_25K),
        rx("1066", mhz(156) + 32_500, MODE_FM, STEP_25K),
        rx("67", mhz(156) + 37_500, MODE_FM, STEP_25K),
        rx("68", mhz(156) + 42_500, MODE_FM, STEP_25K),
        rx("69", mhz(156) + 47_500, MODE_FM, STEP_25K),
        rx("70", mhz(156) + 52_500, MODE_FM, STEP_25K),
        rx("71", mhz(156) + 57_500, MODE_FM, STEP_25K),
        rx("72", mhz(156) + 62_500, MODE_FM, STEP_25K),
        rx("73", mhz(156) + 67_500, MODE_FM, STEP_25K),
        rx("74", mhz(156) + 72_500, MODE_FM, STEP_25K),
        rx("77", mhz(156) + 87_500, MODE_FM, STEP_25K),
        rx("1078", mhz(156) + 92_500, MODE_FM, STEP_25K),
        rx("1079", mhz(156) + 97_500, MODE_FM, STEP_25K),
        rx("1080", mhz(157) + 2_500, MODE_FM, STEP_25K),
        rx("1081", mhz(157) + 7_500, MODE_FM, STEP_25K),
        rx("1082", mhz(157) + 12_500, MODE_FM, STEP_25K),
        rx("1083", mhz(157) + 17_500, MODE_FM, STEP_25K),
        rx("84", mhz(161) + 82_500, MODE_FM, STEP_25K),
        rx("85", mhz(161) + 87_500, MODE_FM, STEP_25K),
        rx("86", mhz(161) + 92_500, MODE_FM, STEP_25K),
        rx("87", mhz(157) + 37_500, MODE_FM, STEP_25K),
        rx("88", mhz(157) + 42_500, MODE_FM, STEP_25K),
        rx("AIS 1", mhz(161) + 97_500, MODE_FM, STEP_25K),
        rx("AIS 2", mhz(162) + 2_500, MODE_FM, STEP_25K),
    )

    // 47 CFR 95.963 section order; the offsets are not monotonic (CB23 is 27.255).
    private val CB_OFFSETS = longArrayOf(
        2_696_500L, 2_697_500L, 2_698_500L,
        2_700_500L, 2_701_500L, 2_702_500L, 2_703_500L, 2_705_500L,
        2_706_500L, 2_707_500L, 2_708_500L, 2_710_500L, 2_711_500L,
        2_712_500L, 2_713_500L, 2_715_500L, 2_716_500L, 2_717_500L,
        2_718_500L, 2_720_500L, 2_721_500L, 2_722_500L, 2_725_500L,
        2_723_500L, 2_724_500L, 2_726_500L, 2_727_500L, 2_728_500L,
        2_729_500L, 2_730_500L, 2_731_500L, 2_732_500L, 2_733_500L,
        2_734_500L, 2_735_500L, 2_736_500L, 2_737_500L, 2_738_500L,
        2_739_500L, 2_740_500L,
    )

    private val CB = CB_OFFSETS.mapIndexed { i, freq -> rx("CB${i + 1}", freq, MODE_AM, STEP_10K) }

    val all: List<ChannelPack> = ChannelPackId.entries.map { byId(it) }

    fun byId(id: ChannelPackId): ChannelPack = when (id) {
        ChannelPackId.Calling -> ChannelPack(id, CALLING)
        ChannelPackId.Airband -> ChannelPack(id, AIRBAND)
        ChannelPackId.Marine -> ChannelPack(id, MARINE)
        ChannelPackId.Cb -> ChannelPack(id, CB)
    }

    /**
     * The pack's channel records at [numbers] (the radio's free channel numbers) in [zone]. Each record carries
     * the row's mode, step and receive-only flag; the name is the row's name.
     */
    fun records(id: ChannelPackId, zone: Int, numbers: List<Int>): List<ByteArray> {
        val pack = byId(id)
        require(numbers.size >= pack.rows.size) { "${pack.rows.size} numbers are needed for ${id.label}" }
        require(numbers.all { it in 0 until ChannelRecord.MAX_CHANNELS })
        return pack.rows.mapIndexed { i, row ->
            ChannelRecord.packRow(numbers[i], zone, row.freq10Hz, row.name, row.mode, row.step, row.rxOnly)
        }
    }
}
