// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.bridge

import dev.lodestone.companion.repoFile
import dev.lodestone.companion.ui.Route
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** lode-slim-36: the Companion has no desktop bridge, so no TCP listener starts and the screen is gone. */
class DesktopBridgeGoneTest {
    private val main = "companion/app/src/main/java/dev/lodestone/companion"

    @Test fun theBridgeSourcesAreGone() {
        val root = repoFile("README.md").parentFile
        for (f in listOf("session/DesktopBridge.kt", "ui/DesktopBridgeScreen.kt", "protocol/Rigctld.kt", "protocol/KissBridge.kt")) {
            assertFalse("$f is still there", File(root, "$main/$f").exists())
        }
    }

    @Test fun noMainSourceListensOnATcpPort() {
        val root = repoFile("README.md").parentFile
        val hits = File(root, main).walkTopDown().filter { it.extension == "kt" }
            .filter { f -> f.readText().let { "ServerSocket" in it || "4532" in it || "8001" in it } }
            .map { it.name }.toList()
        assertEquals(emptyList<String>(), hits)
    }

    @Test fun theMoreRoutesHaveNoDesktopBridge() {
        assertFalse(Route.values().any { it.name == "DesktopBridge" })
    }
}
