// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

/**
 * Lodestone companion, M12: a net roster imported from CSV.
 *
 * Pure, no Android types. The roster is a list of callsigns with the notes the CSV carried; the
 * import keeps the first row for a callsign and ignores blank lines and a header. `missing` answers
 * the question the net control screen asks: who on the roster has not checked in.
 */
object NetRoster {

    /** One roster row: the callsign, the name note and the grid square, all as the CSV gave them. */
    data class Row(val callsign: String, val nameNote: String, val gridSquare: String)

    /** The CSV header a roster file may start with; it is not a row. */
    private val HEADER = Regex("""(?i)^callsign\b""")

    /**
     * Parse a roster CSV. Fields may be quoted (with `""` as a quote inside), rows may carry a
     * trailing comma, blank lines are skipped, a header is skipped, and a callsign already seen
     * (case-insensitively) keeps its first row. A row needs at least a callsign.
     */
    fun parse(text: String): List<Row> {
        val out = LinkedHashMap<String, Row>()
        for (line in text.lineSequence()) {
            val fields = split(line)
            val call = fields.firstOrNull()?.trim().orEmpty()
            if (call.isEmpty()) continue
            if (HEADER.containsMatchIn(call)) continue
            val key = call.lowercase()
            if (key in out) continue
            out[key] = Row(call, fields.getOrNull(1)?.trim().orEmpty(), fields.getOrNull(2)?.trim().orEmpty())
        }
        return out.values.toList()
    }

    /**
     * The roster's callsigns that are not in [checkedIn], in roster order. The comparison is
     * case-insensitive, so a net control screen's entry matches the roster whatever its case.
     */
    fun missing(roster: List<Row>, checkedIn: Collection<String>): List<String> {
        val present = checkedIn.mapNotNull { it.trim().takeIf { c -> c.isNotEmpty() } }.map { it.lowercase() }.toSet()
        return roster.map { it.callsign }.filter { it.lowercase() !in present }
    }

    /** The callsigns a net session has checked in, lower-cased, for [missing]. */
    fun checkedInCalls(session: NetSession?): Set<String> =
        session?.entries.orEmpty().mapNotNull { it.callsign.trim().takeIf { c -> c.isNotEmpty() } }.map { it.lowercase() }.toSet()

    /** Split one CSV line on commas outside quotes, dropping the quotes. */
    private fun split(line: String): List<String> {
        val out = ArrayList<String>()
        val cur = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < line.length) {
            val c = line[i]
            when {
                inQuotes && c == '"' && i + 1 < line.length && line[i + 1] == '"' -> { cur.append('"'); i++ }
                c == '"' -> inQuotes = !inQuotes
                c == ',' && !inQuotes -> { out.add(cur.toString()); cur.setLength(0) }
                else -> cur.append(c)
            }
            i++
        }
        out.add(cur.toString())
        return out
    }
}
