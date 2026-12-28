// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
// Ported from Ferrite; its Required Notice and licence stay in LICENSE.md at the repository root.
package dev.lodestone.companion.pocsag

/**
 * POCSAG from discriminator audio, ported from the radio's host decoder
 * (`digimodes/upocsag`: `bch.rs`, `decode.rs`, `demod.rs`). Receive only: the audio is read,
 * never stored, and nothing here transmits.
 *
 * The radio's BK4829 FSK modem finds the sync word and hands over codewords; this decoder does the
 * same from audio samples: a matched filter per bit, a threshold, a clock PLL, the sync word in
 * either polarity, then the BCH(31,21) correction and the codeword decoder.
 */

/** One received page. [alpha] and [numeric] are the two readings of the same message bits. */
data class Message(
    val baud: Int,
    val address: Int,
    val function: Int,
    val errors: Int,
    val truncated: Boolean,
    val data: ByteArray,
    val bits: Int,
) {
    /** The message as 7-bit ASCII, control characters included. */
    val alpha: String
        get() {
            val out = StringBuilder()
            for (i in 0 until bits / 7) {
                out.append(take(i * 7, 7).toChar())
            }
            return out.toString()
        }

    /** The message as numeric characters (4 bits each), as a pager shows them. */
    val numeric: String
        get() {
            val out = StringBuilder()
            for (i in 0 until bits / 4) {
                out.append(NUMERIC[take(i * 4, 4)])
            }
            return out.toString()
        }

    private fun take(at: Int, n: Int): Int {
        var v = 0
        for (k in 0 until n) {
            v = v or (((data[(at + k) / 8].toInt() shr (7 - (at + k) % 8)) and 1) shl k)
        }
        return v
    }

    companion object {
        /** The numeric alphabet, codes 0 to 15 (A spare, B urgent, E and F brackets). */
        val NUMERIC: String = "0123456789.U -]["
    }
}

/** BCH(31,21) with even parity: the codeword code and the correction. */
internal object Bch {
    private const val GEN = 0x769
    private val syn = IntArray(31) { rem(1 shl it) }

    private fun rem(w0: Int): Int {
        var w = w0
        var i = 30
        while (i >= 10) {
            if ((w ushr i) and 1 != 0) w = w xor (GEN shl (i - 10))
            i--
        }
        return w
    }

    /** A codeword from its 21 data bits (the flag in bit 20). */
    fun encode(data: Int): Int {
        val w = (data and 0x1F_FFFF) shl 10
        val w2 = w or rem(w)
        val cw = (w2 shl 1)
        return cw or (Integer.bitCount(cw) and 1)
    }

    /** The codeword with up to two bit errors corrected, and how many; null if it cannot be. */
    fun correct(cw: Int): Pair<Int, Int>? {
        val s = rem(cw ushr 1)
        val parityOk = Integer.bitCount(cw) and 1 == 0
        if (s == 0) return if (parityOk) Pair(cw, 0) else Pair(cw xor 1, 1)
        val one = syn.indexOfFirst { it == s }
        if (one >= 0) {
            val c = cw xor (2 shl one)
            return if (parityOk) Pair(c xor 1, 2) else Pair(c, 1)
        }
        if (!parityOk) return null
        for (a in 0 until 31) {
            val rest = s xor syn[a]
            val j = (a + 1 until 31).firstOrNull { syn[it] == rest } ?: continue
            return Pair(cw xor (2 shl a) xor (2 shl j), 2)
        }
        return null
    }
}

/** Codewords to pages. The buffer is [n] bytes; the default 256 holds 292 characters. */
class Decoder(private val n: Int = 256) {
    var baud: Int = 0
        internal set
    private val buf = ByteArray(n)
    private var bits = 0
    private var address: Int? = null
    private var function = 0
    private var errors = 0
    private var tailBad = 0
    private var truncated = false
    private var slot = 0

    /** A batch starts: the next codeword is in slot 0. */
    fun sync() {
        slot = 0
    }

    /** The next codeword of the batch. */
    fun word(cw: Int, found: (Message) -> Unit) {
        val frame = (slot / 2).coerceAtMost(7)
        slot = (slot + 1).coerceAtMost(16)
        when (val fixed = Bch.correct(cw)) {
            null -> {
                if (address != null) {
                    errors += 1
                    tailBad += 1
                    append((cw ushr 11) and 0xF_FFFF)
                }
            }
            else -> {
                val (c, _) = fixed
                if (c == IDLE) {
                    end(found)
                    return
                }
                if ((c ushr 31) and 1 == 0) {
                    // An address codeword: its low three bits are the frame.
                    end(found)
                    address = ((c ushr 13) and 0x3_FFFF) shl 3 or frame
                    function = (c ushr 11) and 3
                    errors = 0
                    tailBad = 0
                    truncated = false
                } else {
                    tailBad = 0
                    append((c ushr 11) and 0xF_FFFF)
                }
            }
        }
    }

    /** The transmission ended: report the page in progress. */
    fun end(found: (Message) -> Unit) {
        if (!truncated && tailBad > 0) {
            val keep = bits - 20 * tailBad
            for (b in keep until bits) {
                buf[b / 8] = (buf[b / 8].toInt() and (0x80 shr (b % 8)).inv()).toByte()
            }
            bits = keep
            errors -= tailBad
        }
        tailBad = 0
        val addr = address
        address = null
        if (addr != null) {
            found(Message(baud, addr, function, errors, truncated, buf.copyOf(), bits))
        }
        buf.fill(0)
        bits = 0
        errors = 0
        truncated = false
    }

    private fun append(v: Int) {
        if (address == null) return
        for (k in 19 downTo 0) {
            if (bits == n * 8) {
                truncated = true
                return
            }
            buf[bits / 8] = (buf[bits / 8].toInt() or (((v shr k) and 1) shl (7 - bits % 8))).toByte()
            bits += 1
        }
    }

    companion object {
        const val SYNC = 0x7CD2_15D8
        const val IDLE = 0x7A89_C197
        val BAUDS = intArrayOf(512, 1200, 2400)
    }
}

/** Discriminator audio in, pages out, at 512, 1200 and 2400 baud at once. */
class Receiver(rateHz: Int, n: Int = 256) {
    private val ring = ShortArray(64)
    private var pos = 0
    private val decay = 31 - Integer.numberOfLeadingZeros(rateHz / 8)
    private val ch = Array(3) { i ->
        Channel(
            // The moving average looks back one bit, so the window cannot exceed the 64-sample ring: at 12 kHz the
            // three windows are 24, 10 and 5 samples, and a rate that divides faster would read past its start.
            len = ((rateHz + Decoder.BAUDS[i] / 2) / Decoder.BAUDS[i]).coerceAtMost(64),
            step = ((Decoder.BAUDS[i].toLong() shl 32) + rateHz - 1) / rateHz,
        )
    }
    private val locks = arrayOfNulls<Lock>(3)
    private var owner: Int? = null
    private val dec = Decoder(n)

    /** Feed one sample. [found] gets each page when it ends. */
    fun push(x: Short, found: (Message) -> Unit) {
        val p = pos
        pos = (pos + 1) % 64
        for (i in 0 until 3) {
            val c = ch[i]
            c.sum += x.toInt() - ring[(p + 64 - c.len) % 64].toInt()
            val y = c.sum
            if (y > c.peak) c.peak += (y - c.peak) shr 1 else c.peak -= (c.peak - y) shr decay
            if (y < c.valley) c.valley -= (c.valley - y) shr 1 else c.valley += (y - c.valley) shr decay
            val d = y - ((c.peak shr 1) + (c.valley shr 1))
            val high = d > 0
            val before = c.pll
            c.pll = (c.pll + c.step).toInt()
            if (high != (c.d > 0)) {
                val t = (kotlin.math.abs(d.toLong()) shl 8) / kotlin.math.abs((d - c.d).toLong()).coerceAtLeast(1)
                val ideal = (c.step.toLong() shr 8) * t
                // Wrap the phase error to one signed cycle before taking a quarter step.
                val error = (c.pll - ideal).toInt()
                c.pll -= error shr 2
            }
            c.d = d
            if (before >= 0 && c.pll < 0) {
                c.sr = (c.sr shl 1) or (if (high) 1 else 0)
                bit(i, if (high) 1 else 0, c.sr, found)
            }
        }
        ring[p] = x
    }

    /** The transmission ended: report the page in progress. */
    fun flush(found: (Message) -> Unit) {
        for (i in 0 until 3) locks[i] = null
        owner = null
        dec.end(found)
    }

    private fun bit(i: Int, bit: Int, sr: Int, found: (Message) -> Unit) {
        val l = locks[i]
        if (l == null) {
            val invert = when {
                (sr xor Decoder.SYNC).countOneBits() <= 2 -> 0
                (sr.inv() xor Decoder.SYNC).countOneBits() <= 2 -> -1
                else -> return
            }
            locks[i] = Lock(invert, 0, 0, 0, 0)
            batch(i)
            return
        }
        val word = (l.word shl 1) or bit
        val nbits = l.nbits + 1
        if (nbits < 32) {
            locks[i] = l.copy(word = word, nbits = nbits)
            return
        }
        val w = word xor l.invert
        var bad = l.bad
        val keep = if (l.words < 16) {
            bad = if (Bch.correct(w) != null) 0 else l.bad + 1
            if (owner == i) dec.word(w, found)
            l.words += 1
            bad < 2
        } else if ((w xor Decoder.SYNC).countOneBits() <= 4) {
            l.words = 0
            batch(i)
            true
        } else {
            false
        }
        locks[i] = if (keep) l.copy(word = word, nbits = 0, bad = bad) else null
        if (!keep && owner == i) {
            owner = null
            dec.end(found)
        }
    }

    private fun batch(i: Int) {
        if (owner == null) {
            owner = i
            dec.baud = Decoder.BAUDS[i]
        }
        if (owner == i) dec.sync()
    }

    private class Channel(val len: Int, val step: Long) {
        var sum = 0
        var peak = 0
        var valley = 0
        var pll = 0
        var d = 0
        var sr = 0
    }

    private data class Lock(val invert: Int, var bad: Int, var word: Int, var nbits: Int, var words: Int)
}
