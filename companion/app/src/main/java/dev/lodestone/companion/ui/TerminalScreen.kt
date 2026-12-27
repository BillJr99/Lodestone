// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lodestone.companion.protocol.VtScreen
import dev.lodestone.companion.session.ConnectionUi
import dev.lodestone.companion.session.Stage
import dev.lodestone.companion.transport.LinkMode

/** Display the complete Link screen description. The keypad stays in Live View. */
@Composable
fun TerminalScreen(lines: List<String>, c: ConnectionUi) {
    val snapshot = remember(lines) {
        // Link sends whole lines. A description can exceed the cable terminal's 80 by 24 cells.
        val s = VtScreen(maxOf(80, lines.maxOfOrNull { it.length } ?: 0), maxOf(24, lines.size))
        if (lines.isNotEmpty()) s.feed(lines.joinToString("\n").toByteArray(Charsets.US_ASCII))
        s
    }
    val ink = Color(0xFF7FE0D0)
    Column(Modifier.testTag("screen-terminal")) {
        if (c.stage != Stage.Ready || c.mode != LinkMode.Link) {
            Banner("Connect to a radio (More, Connect) to see its Link screen text.", modifier = Modifier.padding(top = 12.dp))
            return@Column
        }
        Text(
            "The radio sends a text description of its screen. Scroll to see the rest.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 8.dp),
        )
        Box(
            Modifier.fillMaxWidth().padding(top = 8.dp)
                .background(Color(0xFF10181A), RoundedCornerShape(10.dp))
                .padding(12.dp)
                .testTag("terminal-screen")
                .horizontalScroll(rememberScrollState()),
        ) {
            if (lines.isEmpty()) {
                Text("Waiting for the radio terminal...", fontFamily = FontFamily.Monospace, color = ink, fontSize = 12.sp)
            } else Column(Modifier.verticalScroll(rememberScrollState())) {
                for (r in 0 until snapshot.rows) {
                    val annotated = buildAnnotatedString {
                        for ((text, inRev) in snapshot.rowSpans(r)) {
                            if (inRev) {
                                withStyle(SpanStyle(background = ink, color = Color(0xFF10181A))) { append(text) }
                            } else {
                                withStyle(SpanStyle(color = ink)) { append(text) }
                            }
                        }
                        if (length == 0) append(' ') // Keep a blank row at the same height as its neighbors.
                    }
                    Text(annotated, fontFamily = FontFamily.Monospace, fontSize = 12.sp, maxLines = 1)
                }
            }
        }
    }
}
