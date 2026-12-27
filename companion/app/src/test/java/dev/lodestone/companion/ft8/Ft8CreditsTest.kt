// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ft8

import dev.lodestone.companion.repoFile
import org.junit.Assert.assertTrue
import org.junit.Test

class Ft8CreditsTest {
    @Test fun readmeCreditsNameFt8Lib() {
        val readme = repoFile("README.md").readText().substringAfter("# Credits and licences")
        val expected = listOf(
            "ft8_lib", "9fec6ca39886edbf96f4f5e71edc76da5074e871", "MIT", "kissfft",
            "BSD-3-Clause", "No code from WSJT-X is copied or linked.",
        )
        for (item in expected) assertTrue("Missing credit $item", item in readme)
    }
}
