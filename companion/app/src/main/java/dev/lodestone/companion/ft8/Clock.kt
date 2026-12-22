package dev.lodestone.companion.ft8

fun interface Clock {
    fun nowMs(): Long
}

object SystemClock : Clock {
    override fun nowMs() = java.lang.System.currentTimeMillis()
}
