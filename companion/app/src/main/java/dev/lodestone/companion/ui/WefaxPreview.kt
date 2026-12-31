// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import dev.lodestone.companion.wefax.WefaxDecoder

/** Decode complete, full-width rows from a packed weather fax snapshot. */
internal fun weatherFaxBitmap(snapshot: ByteArray, lineCount: Int): Bitmap? {
    val pixelsPerLine = WefaxDecoder.PIXELS_PER_LINE
    val available = (snapshot.size.toLong() * 8 / pixelsPerLine).toInt()
    val rows = minOf(lineCount, WefaxDecoder.MAX_LINES, available)
    if (rows <= 0) return null
    val bitmap = Bitmap.createBitmap(pixelsPerLine, rows, Bitmap.Config.RGB_565)
    val scanline = IntArray(pixelsPerLine)
    for (y in 0 until rows) {
        val base = y * pixelsPerLine
        scanline.fill(Color.WHITE)
        for (x in 0 until pixelsPerLine) {
            val index = base + x
            if ((snapshot[index / 8].toInt() shr (7 - index % 8)) and 1 == 1) scanline[x] = Color.BLACK
        }
        bitmap.setPixels(scanline, 0, pixelsPerLine, 0, y, pixelsPerLine, 1)
    }
    return bitmap
}

@Composable
internal fun WefaxPreview(snapshot: ByteArray, lineCount: Int, modifier: Modifier = Modifier) {
    val image = remember(snapshot, lineCount) { weatherFaxBitmap(snapshot, lineCount)?.asImageBitmap() }
    if (image == null) {
        Text(
            "Waiting for weather fax",
            modifier = modifier.testTag("wefax-preview-empty"),
            style = MaterialTheme.typography.bodyMedium,
        )
        return
    }
    Image(
        image,
        contentDescription = "Weather fax preview",
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 1.dp)
            .aspectRatio(image.width.toFloat() / image.height)
            .testTag("wefax-preview"),
        contentScale = ContentScale.FillBounds,
        filterQuality = FilterQuality.None,
    )
}
