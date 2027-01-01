// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** The phone's SQLite repeater store (Robolectric supplies the framework). */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class SqliteRepeaterStoreTest {
    private fun store() = SqliteRepeaterStore(ApplicationProvider.getApplicationContext(), "rxonly-test.db")

    @Test fun roundTripKeepsReceiveOnly() {
        val r = ChirpCsv.parse("Name,Frequency,Duplex\nA,146.52,off\n").repeaters.single()
        val s = store()
        try {
            s.addAll(listOf(r))
            val back = s.all().single()
            assertTrue(back.rxOnly)
            assertEquals("", back.duplex)
            assertEquals(146.52, back.rxMhz, 1e-9)
        } finally {
            s.clear()
        }
    }
}
