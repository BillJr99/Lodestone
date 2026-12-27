// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.protocol

/**
 * Home-screen widget data read from the last Link state (STATE's answer and the
 * heard list as last received). Pure formatting over cached state: it never
 * touches the radio and never keys it.
 */
data class SlotStatus(val slotLine: String, val heardLine: String)

/** The lettered name of slot [index], or null when it is not a radio slot. */
fun slotLetter(index: Int): Char? = "ABC".getOrNull(index)

/** The active slot's frequency line, or a fallback when the radio state is missing. */
fun activeSlotLine(radio: RadioState?): String {
    if (radio == null) return "Radio not connected"
    val letter = slotLetter(radio.activeSlot) ?: return "Unknown"
    val slot = radio.slots.getOrNull(radio.activeSlot) ?: return "Unknown"
    if (slot.off) return "Slot $letter  Off"
    val name = if (slot.name.isNotBlank()) "  ${slot.name}" else "  VFO"
    val channel = slot.channelNumber?.let { "  CH $it" } ?: ""
    return "Slot $letter  ${Format.frequency(slot.freq10Hz)} MHz  ${slot.modeName}$name$channel"
}

/** The most recently heard station, or null when the heard list is empty. */
fun lastHeardStation(stations: List<Station>): Station? = stations.minByOrNull { it.agoSeconds }

/** The last-heard line for the widget. */
fun lastHeardLine(stations: List<Station>): String {
    val s = lastHeardStation(stations) ?: return "No stations heard yet"
    return "Last heard: ${s.call}  ${Format.ago(s.agoSeconds)}"
}

/** The whole widget content from the last Link state. */
fun homeSlotStatus(radio: RadioState?, stations: List<Station>): SlotStatus =
    SlotStatus(activeSlotLine(radio), lastHeardLine(stations))
