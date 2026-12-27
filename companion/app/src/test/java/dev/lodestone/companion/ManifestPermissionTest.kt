// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion

import org.junit.Assert.assertEquals
import org.junit.Test
import org.w3c.dom.Element
import javax.xml.parsers.DocumentBuilderFactory

/** The manifest allowlist. Permissions stay explicit as Companion features change. */
class ManifestPermissionTest {
    @Test fun test_manifest_permission_allowlist() {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(repoFile("companion/app/src/main/AndroidManifest.xml"))
        val permissions = doc.getElementsByTagName("uses-permission")
        assertEquals(11, permissions.length)
        val expected = listOf(
            Perm("android.permission.BLUETOOTH", "30", null),
            Perm("android.permission.BLUETOOTH_ADMIN", "30", null),
            Perm("android.permission.ACCESS_FINE_LOCATION", "30", null),
            Perm("android.permission.BLUETOOTH_SCAN", null, "neverForLocation"),
            Perm("android.permission.BLUETOOTH_CONNECT", null, null),
            Perm("android.permission.INTERNET", null, null),
            Perm("android.permission.ACCESS_NETWORK_STATE", null, null),
            Perm("android.permission.REQUEST_INSTALL_PACKAGES", null, null),
            Perm("android.permission.RECORD_AUDIO", null, null),
            Perm("android.permission.ACCESS_COARSE_LOCATION", null, null),
            Perm("android.permission.POST_NOTIFICATIONS", null, null),
        )
        expected.forEachIndexed { index, want ->
            val node = permissions.item(index) as Element
            assertEquals(want.name, node.getAttribute("android:name"))
            assertEquals(want.maxSdk ?: "", node.getAttribute("android:maxSdkVersion"))
            assertEquals(want.flags ?: "", node.getAttribute("android:usesPermissionFlags"))
        }
        val features = doc.getElementsByTagName("uses-feature")
        assertEquals(2, features.length)
        listOf("android.hardware.bluetooth_le", "android.hardware.microphone").forEachIndexed { index, name ->
            val feature = features.item(index) as Element
            assertEquals(name, feature.getAttribute("android:name"))
            assertEquals("false", feature.getAttribute("android:required"))
        }
    }

    private data class Perm(val name: String, val maxSdk: String?, val flags: String?)
}
