// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion

import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.w3c.dom.Element

class ManifestAudioOnlyTest {
    @Test fun audioNeedsNoPlaybackPermissionOrBackgroundService() {
        val file = repoFile("companion/app/src/main/AndroidManifest.xml")
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("uses-permission")
        val permissions = (0 until nodes.length).map { (nodes.item(it) as Element).getAttribute("android:name") }
        assertEquals(1, permissions.count { it == "android.permission.RECORD_AUDIO" })
        assertFalse(permissions.any { "MODIFY_AUDIO_SETTINGS" in it || "FOREGROUND_SERVICE" in it })
        assertEquals(0, doc.getElementsByTagName("service").length)
    }
}
