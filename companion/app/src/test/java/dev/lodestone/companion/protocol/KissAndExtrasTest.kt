// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.protocol

import org.junit.Assert.*
import org.junit.Test

class KissAndExtrasTest {
    @Test fun kissEscapesAndDecodes() {
        val data = byteArrayOf(1, Kiss.FEND.toByte(), 2, Kiss.FESC.toByte(), 3)
        val wire = Kiss.encode(Kiss.CMD_DATA, data)
        assertEquals(Kiss.FEND, wire.first().toInt() and 0xFF); assertEquals(Kiss.FEND, wire.last().toInt() and 0xFF)
        assertEquals(1, wire.drop(1).dropLast(1).count { (it.toInt() and 0xFF) == Kiss.FEND } + 1)
        val frames = KissDecoder().feed(wire)
        assertEquals(listOf(KissFrame(0, 0, data)), frames)
    }

    @Test fun kissDecoderHandlesSplitsAndBackToBackFends() {
        val d = KissDecoder()
        val a = Kiss.encode(Kiss.CMD_DATA, byteArrayOf(9, 8)); val b = Kiss.encode(Kiss.CMD_TXDELAY, byteArrayOf(30))
        val all = a + b
        val out = d.feed(all.copyOf(3)) + d.feed(all.copyOfRange(3, all.size))
        assertEquals(2, out.size); assertEquals(Kiss.CMD_TXDELAY, out[1].cmd)
    }

    @Test fun kissBadEscapeDropsTheFrame() {
        val d = KissDecoder()
        val out = d.feed(byteArrayOf(Kiss.FEND.toByte(), 0, 1, Kiss.FESC.toByte(), 0x55, 2, Kiss.FEND.toByte()))
        assertTrue(out.isEmpty()); assertEquals(1, d.dropped)
    }

    @Test fun kissParameterFrames() {
        assertArrayEquals(byteArrayOf(0xC0.toByte(), 1, 30, 0xC0.toByte()), Kiss.setTxDelayMs(300))
        assertArrayEquals(byteArrayOf(0xC0.toByte(), 2, 63, 0xC0.toByte()), Kiss.setP(63))
        assertArrayEquals(byteArrayOf(0xC0.toByte(), 3, 10, 0xC0.toByte()), Kiss.setSlotTimeMs(100))
    }

    @Test fun ax25UiRoundTrip() {
        val raw = Ax25Frame.encodeUi("N0CALL-7", "APLDST", listOf("WIDE1-1"), ">hello")
        val f = Ax25Frame.parse(raw)!!
        assertEquals("N0CALL-7", f.source); assertEquals("APLDST", f.destination); assertEquals(listOf("WIDE1-1"), f.via)
        assertEquals(0x03, f.control); assertEquals(0xF0, f.pid); assertEquals(">hello", f.info)
        assertEquals("N0CALL-7>APLDST,WIDE1-1", f.header)
    }

    @Test fun ax25RejectsShortAndUnterminatedAddresses() {
        assertNull(Ax25Frame.parse(ByteArray(10)))
        assertNull(Ax25Frame.parse(ByteArray(40) { 0x40 }))
    }

    @Test fun geoDistanceAndBearing() {
        // Philadelphia to New York: about 130 km, bearing about 49 degrees.
        val d = Geo.distanceKm(39.9526, -75.1652, 40.7128, -74.0060)
        assertEquals(129.6, d, 2.0)
        assertEquals(49.0, Geo.bearingDeg(39.9526, -75.1652, 40.7128, -74.0060), 1.5)
        assertEquals(0.0, Geo.bearingDeg(0.0, 0.0, 1.0, 0.0), 0.5)
        assertEquals(90.0, Geo.bearingDeg(0.0, 0.0, 0.0, 1.0), 0.5)
        assertEquals("N", Geo.compass(359.0)); assertEquals("E", Geo.compass(90.0)); assertEquals("SW", Geo.compass(225.0))
    }

    @Test fun stationsRoundTrip() {
        val st = dev.lodestone.companion.transport.MockRadio.demoStations()
        val w = Writer().u8(st.size)
        st.forEach { Station.write(w, it) }
        val (n, back) = Station.parsePage(w.toBytes())
        assertEquals(st.size, n); assertEquals(st.map { it.call }, back.map { it.call })
        assertEquals(38.0100, back[0].lat!!, 1e-6); assertNull(back.last().lat); assertEquals("Truck", back.last().symbol)
    }

    @Test fun channelsParse() {
        val rec = Writer().u16(3).u16(1).u32(14_652_000).bytes("N0CALL-1".toByteArray().copyOf(16)).toBytes()
        val d = Writer().u16(4).u16(3).u8(rec.size).bytes(rec).toBytes()
        val (next, list) = Channel.parseMany(d)
        assertEquals(4, next); assertEquals(Channel(3, 1, 14_652_000, "N0CALL-1"), list.single())
        assertEquals(146.52, list.single().freqMhz, 1e-9)
    }

    @Test fun liveViewText() {
        assertEquals(listOf("screen home", "bar lock=0"), LiveView.parse(byteArrayOf(0) + "screen home\nbar lock=0\n".toByteArray()))
        assertTrue(LiveView.parse(ByteArray(0)).isEmpty())
    }

    @Test fun sstvCropAndModes() {
        assertArrayEquals(intArrayOf(0, 0, 1000, 800), SstvImage.crop(1000, 800))
        assertArrayEquals(intArrayOf(500, 0, 2000, 1600), SstvImage.crop(3000, 1600))
        assertArrayEquals(intArrayOf(0, 500, 800, 640), SstvImage.crop(800, 1640 ))
        assertEquals(36, SstvMode.Robot36.seconds); assertFalse(SstvMode.PD120.radioSends); assertEquals(4, SstvMode.entries.count { it.radioSends })
    }
}
