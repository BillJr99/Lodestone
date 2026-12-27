// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ft8

import android.media.AudioTrack
import dev.lodestone.companion.transport.RadioTransport
import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.util.jar.JarFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Ft8ReceiveOnlyTest {
    @Test fun productionClassesHaveNoRadioOutputOrNetworkDependencies() {
        val classes = File(Ft8Decoder::class.java.protectionDomain.codeSource.location.toURI())
        val decoder = "dev/lodestone/companion/ft8/"
        val screen = "dev/lodestone/companion/ui/Ft8"
        fun included(name: String) =
            name.endsWith(".class") && (name.startsWith(decoder) || name.startsWith(screen))
        fun checkClasses(names: List<String>, open: (String) -> InputStream) {
            assertTrue("Expected compiled decoder classes in $classes", names.any { it.startsWith(decoder) })
            assertTrue("Expected compiled screen classes in $classes", names.any { it.startsWith(screen) })
            for (name in names) {
                val prohibited = open(name).use(::restrictedReferences)
                assertTrue("$name: $prohibited", prohibited.isEmpty())
            }
        }

        if (classes.isDirectory) {
            val names = classes.walkTopDown().filter { it.isFile }
                .map { it.relativeTo(classes).invariantSeparatorsPath }.filter(::included).toList()
            checkClasses(names) { classes.resolve(it).inputStream() }
        } else {
            JarFile(classes).use { jar ->
                val names = jar.entries().asSequence().map { it.name }.filter(::included).toList()
                checkClasses(names) { jar.getInputStream(jar.getJarEntry(it)) }
            }
        }
    }

    @Test fun literalWordsAreFineButResolvedTypesAreRejected() {
        fun references(name: String): Set<String> =
            checkNotNull(javaClass.getResourceAsStream("$name.class")).use(::restrictedReferences)
        assertEquals(emptySet<String>(), references("CleanFt8Dependency"))
        val bad = references("BadFt8Dependency")
        assertTrue(bad.toString(), bad.any { it.contains("RadioTransport") })
        assertTrue(bad.toString(), bad.any { it.contains("android/media/AudioTrack") })
    }

    private fun restrictedReferences(input: InputStream): Set<String> = DataInputStream(input).use { data ->
        check(data.readInt() == 0xCAFEBABE.toInt())
        data.readInt() // Minor and major version.
        val count = data.readUnsignedShort()
        val text = arrayOfNulls<String>(count)
        val types = mutableSetOf<Int>()
        var index = 1
        while (index < count) {
            when (val tag = data.readUnsignedByte()) {
                1 -> text[index] = data.readUTF()
                3, 4 -> data.readInt()
                5, 6 -> { data.readLong(); index++ }
                7, 16 -> types.add(data.readUnsignedShort())
                8, 19, 20 -> data.readUnsignedShort()
                9, 10, 11, 17, 18 -> data.readInt()
                12 -> { data.readUnsignedShort(); types.add(data.readUnsignedShort()) }
                15 -> { data.readUnsignedByte(); data.readUnsignedShort() }
                else -> error("Unsupported class constant tag $tag")
            }
            index++
        }
        repeat(3) { data.readUnsignedShort() } // Access flags, this class and superclass.
        repeat(data.readUnsignedShort()) { data.readUnsignedShort() } // Implemented interfaces.
        repeat(2) { // Field and method descriptor indices.
            repeat(data.readUnsignedShort()) {
                data.readUnsignedShort()
                data.readUnsignedShort()
                types.add(data.readUnsignedShort())
                repeat(data.readUnsignedShort()) {
                    data.readUnsignedShort()
                    data.skipNBytes(data.readInt().toLong())
                }
            }
        }
        types.mapNotNull { text[it] }.filterTo(mutableSetOf()) { type ->
            blocked.any(type::contains)
        }
    }

    private val blocked = listOf(
        "dev/lodestone/companion/transport/", "dev/lodestone/companion/session/",
        "dev/lodestone/companion/protocol/", "dev/lodestone/companion/AppViewModel",
        "android/media/AudioTrack", "android/media/SoundPool", "android/media/MediaPlayer",
        "android/media/ToneGenerator", "android/bluetooth/", "android/hardware/usb/",
        "java/net/", "javax/net/", "java/lang/reflect/", "kotlin/reflect/full/",
    )
}

private class CleanFt8Dependency {
    val words = "AudioTrack RadioTransport PTT decoded receive audio"
}

@Suppress("unused", "DEPRECATION")
private class BadFt8Dependency(private val radio: RadioTransport) {
    fun audio() = AudioTrack(0, 48_000, 4, 2, 4096, 1)
}
