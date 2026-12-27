// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.mirror

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import java.io.ByteArrayOutputStream

/**
 * The Live View text laid out as fixed 40 column by 24 row pages, the shape of the radio's 240 by 320 panel. A line
 * longer than 40 columns wraps; nothing is ever clipped, a long dump just becomes more pages. Row 24 of every page is
 * the footer: `page N of M, age Ns`, plus `, partial` when the radio had more text than was read.
 */
object MirrorPages {
    const val COLUMNS = 40
    const val ROWS = 24
    const val BODY_ROWS = ROWS - 1
    const val WIDTH_PX = 240
    const val HEIGHT_PX = 320

    /** Each page is its [ROWS] rows of at most [COLUMNS] characters. Empty input has no pages. */
    fun layout(lines: List<String>, partial: Boolean, ageSeconds: Long): List<List<String>> {
        val rows = lines.flatMap { wrap(it) }
        if (rows.isEmpty()) return emptyList()
        val chunks = rows.chunked(BODY_ROWS)
        return chunks.mapIndexed { i, body ->
            val footer = "page ${i + 1} of ${chunks.size}, age ${ageSeconds}s" + if (partial) ", partial" else ""
            body + List(BODY_ROWS - body.size) { "" } + footer.take(COLUMNS)
        }
    }

    private fun wrap(line: String): List<String> {
        val clean = line.map { if (it.code in 32..126) it else '?' }.joinToString("")
        return if (clean.isEmpty()) listOf("") else clean.chunked(COLUMNS)
    }

    /** One page as a PNG on the radio panel's size, in a fixed monospace size (6 by 13 pixels a cell). */
    fun png(page: List<String>): ByteArray {
        val bmp = Bitmap.createBitmap(WIDTH_PX, HEIGHT_PX, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.rgb(0x10, 0x18, 0x1A))
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.MONOSPACE
            textSize = 10f
            color = Color.rgb(0x7F, 0xE0, 0xD0)
        }
        val cellH = HEIGHT_PX / ROWS.toFloat()
        page.forEachIndexed { i, row -> canvas.drawText(row, 0f, cellH * (i + 1) - 3f, paint) }
        return ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    }
}
