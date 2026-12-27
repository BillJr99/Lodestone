// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion

import java.io.File

/** A file in the repo, found by walking up from the unit-test working directory. */
fun repoFile(relative: String): File {
    var dir = File(System.getProperty("user.dir") ?: ".")
    var left = 8
    while (left > 0) {
        val candidate = File(dir, relative)
        if (candidate.isFile) return candidate
        dir = dir.parentFile ?: break
        left -= 1
    }
    error("not found: $relative (started at ${System.getProperty("user.dir")})")
}
