// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion

import org.junit.Assert.*
import org.junit.Test
import org.w3c.dom.Element
import javax.xml.parsers.DocumentBuilderFactory

/** The screenshot share provider: one provider, not exported, reaching only cache/mirror/. */
class ManifestProviderTest {
    private fun parse(path: String) = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(repoFile(path))

    @Test fun test_one_unexported_provider_with_one_cache_path() {
        val providers = parse("companion/app/src/main/AndroidManifest.xml").getElementsByTagName("provider")
        // The mirror shares and the contact log's ADIF shares each have their own unexported provider.
        assertEquals(2, providers.length)
        val p = (0 until providers.length).map { providers.item(it) as Element }.single { it.getAttribute("android:authorities").endsWith(".mirror") }
        assertEquals("androidx.core.content.FileProvider", p.getAttribute("android:name"))
        assertEquals("false", p.getAttribute("android:exported"))
        assertEquals("true", p.getAttribute("android:grantUriPermissions"))
        assertEquals("\${applicationId}.mirror", p.getAttribute("android:authorities"))
        assertEquals("@xml/mirror_paths", (p.getElementsByTagName("meta-data").item(0) as Element).getAttribute("android:resource"))

        val paths = parse("companion/app/src/main/res/xml/mirror_paths.xml").documentElement
        val entries = (0 until paths.childNodes.length).map { paths.childNodes.item(it) }.filterIsInstance<Element>()
        assertEquals(1, entries.size)
        assertEquals("cache-path", entries[0].tagName)
        assertEquals("mirror/", entries[0].getAttribute("path"))
    }

    @Test fun test_adif_provider_is_unexported_and_scoped_to_one_cache_dir() {
        val providers = parse("companion/app/src/main/AndroidManifest.xml").getElementsByTagName("provider")
        val p = (0 until providers.length).map { providers.item(it) as Element }.single { it.getAttribute("android:authorities").endsWith(".adif") }
        assertEquals("androidx.core.content.FileProvider", p.getAttribute("android:name"))
        assertEquals("false", p.getAttribute("android:exported"))
        assertEquals("true", p.getAttribute("android:grantUriPermissions"))
        assertEquals("\${applicationId}.adif", p.getAttribute("android:authorities"))
        assertEquals("@xml/adif_paths", (p.getElementsByTagName("meta-data").item(0) as Element).getAttribute("android:resource"))

        val paths = parse("companion/app/src/main/res/xml/adif_paths.xml").documentElement
        val entries = (0 until paths.childNodes.length).map { paths.childNodes.item(it) }.filterIsInstance<Element>()
        assertEquals(1, entries.size)
        assertEquals("cache-path", entries[0].tagName)
        assertEquals("adif-exports/", entries[0].getAttribute("path"))
    }
}
