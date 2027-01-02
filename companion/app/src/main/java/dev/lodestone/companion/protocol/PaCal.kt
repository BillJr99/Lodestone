// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.protocol

/** Card lode-pa-cal: the calibration session state as the radio answers it. */
data class PaCalState(
    val active: Boolean,
    val point: Int,
    val keyed: Boolean,
    val gate: Int,
    val calibrated: Boolean,
    val readings: List<Int?>,
    val skipped: List<Boolean>,
    val table: List<Int>,
    val saveFailed: Boolean = false,
) {
    companion object {
        /** Parse the `pa ...` line the radio answers; null when it is not one. */
        fun parse(line: String): PaCalState? {
            if (!line.startsWith("pa ")) return null
            var active = false
            var point = 0
            var keyed = false
            var gate = 0
            var calibrated = false
            var readings: List<Int?> = List(6) { null }
            var skipped: List<Boolean> = List(6) { false }
            var table: List<Int> = emptyList()
            var fail = false
            for (part in line.removePrefix("pa ").split(' ')) {
                val i = part.indexOf('=')
                if (i <= 0) continue
                val k = part.substring(0, i)
                val v = part.substring(i + 1)
                when (k) {
                    "active" -> active = v == "1"
                    "point" -> point = v.toIntOrNull() ?: 0
                    "keyed" -> keyed = v == "1"
                    "gate" -> gate = v.toIntOrNull() ?: 0
                    "calibrated" -> calibrated = v == "1"
                    "readings" -> {
                        val parts = v.split(',')
                        readings = (0 until 6).map { j ->
                            when (val s = parts.getOrNull(j)) {
                                null, "-" -> null
                                "s" -> null
                                else -> s.toIntOrNull()
                            }
                        }
                        skipped = (0 until 6).map { j -> parts.getOrNull(j) == "s" }
                    }
                    "table" -> table = v.split(',').mapNotNull { it.toIntOrNull() }
                    "fail" -> fail = v == "1"
                }
            }
            return PaCalState(active, point, keyed, gate, calibrated, readings, skipped, table, fail)
        }
    }
}
