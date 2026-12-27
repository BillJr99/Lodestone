// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.mirror

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import androidx.core.content.FileProvider
import java.io.File

/** The Android side of a screenshot share: where captures live, their provider, and the one share intent. */
object MirrorIntents {
    fun root(context: Context) = File(context.cacheDir, "mirror")

    fun authority(context: Context) = "${context.packageName}.mirror"

    fun clock() = ShareClock(SystemClock::elapsedRealtime, System::currentTimeMillis) {
        runCatching { File("/proc/sys/kernel/random/boot_id").readText().trim().ifEmpty { null } }.getOrNull()
    }

    /** All pages in one `ACTION_SEND_MULTIPLE`; the grant is read-only. [text] says how old the screen text was. */
    fun send(context: Context, files: List<File>, text: String): Intent {
        val uris = ArrayList<Uri>(files.map { FileProvider.getUriForFile(context, authority(context), it) })
        return Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "image/png"
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            putExtra(Intent.EXTRA_TEXT, text)
            clipData = ClipData.newRawUri("Radio screen", uris.first()).also { clip -> uris.drop(1).forEach { clip.addItem(ClipData.Item(it)) } }
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }
}
