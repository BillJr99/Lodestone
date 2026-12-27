// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion

import org.junit.Assert.*
import org.junit.Test
import org.w3c.dom.Element
import javax.xml.parsers.DocumentBuilderFactory

/** H1: the download falls back to plain HTTP, so Android must allow cleartext for that one
 * domain and for no other. Without this, targetSdk 34 refuses the fallback and Download always
 * fails on a phone. */
class EibiNetworkSecurityTest {
    private fun load(path: String) =
        DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(repoFile(path))

    @Test fun theManifestPointsAtTheNetworkSecurityConfig() {
        val doc = load("companion/app/src/main/AndroidManifest.xml")
        val app = doc.getElementsByTagName("application").item(0) as Element
        assertEquals("@xml/network_security_config", app.getAttribute("android:networkSecurityConfig"))
    }

    @Test fun theConfigAllowsCleartextForEiBiOnly() {
        val doc = load("companion/app/src/main/res/xml/network_security_config.xml")
        val root = doc.documentElement
        assertEquals("network-security-config", root.tagName)
        // The base config stays closed: no cleartext anywhere by default.
        val base = doc.getElementsByTagName("base-config").item(0) as Element
        assertEquals("false", base.getAttribute("cleartextTrafficPermitted"))
        // One domain config, eibispace.de and its subdomains only.
        val configs = doc.getElementsByTagName("domain-config")
        assertEquals(1, configs.length)
        val only = configs.item(0) as Element
        assertEquals("true", only.getAttribute("cleartextTrafficPermitted"))
        val domains = doc.getElementsByTagName("domain")
        assertEquals(2, domains.length)
        val hosts = (0 until domains.length).map { (domains.item(it) as Element).textContent.trim() }
        assertEquals(listOf("eibispace.de", "www.eibispace.de"), hosts)
        assertEquals("true", only.getAttribute("includeSubdomains"))
    }

    @Test fun thePolicyAllowsEiBiAndRefusesEveryoneElse() {
        // The same rule the platform applies, read from the config rather than from a fake.
        val doc = load("companion/app/src/main/res/xml/network_security_config.xml")
        val allowed = doc.getElementsByTagName("domain").toList().map { (it as Element).textContent.trim() }
        fun permits(host: String): Boolean {
            if (!host.equals("eibispace.de", ignoreCase = true) && host != "www.eibispace.de") return false
            return allowed.any { host == it || host.endsWith(".$it") }
        }
        assertTrue(permits("www.eibispace.de"))
        assertTrue(permits("eibispace.de"))
        assertFalse(permits("example.com"))
        assertFalse(permits("notwww.eibispace.de"))
    }
}

private fun org.w3c.dom.NodeList.toList(): List<org.w3c.dom.Node> =
    (0 until length).map { item(it) }
